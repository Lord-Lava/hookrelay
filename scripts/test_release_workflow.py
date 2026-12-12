"""Tests for the release notes of .github/workflows/release.yml (docs/release-process.md, "Release notes").

Every release tag vX.Y.Z needs a committed, non-empty docs/release-notes/<tag>.md, checked by the step
"Resolve release coordinates" before anything is built; the step "Create the GitHub Release" passes it
with --generate-notes, so GitHub puts it in front of the generated list of pull requests. The step's
own script runs here in a scratch Git repository (bash, as the runner's `shell: bash`); standard
library only.
"""
import os
import re
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
import test_ci_cache_workflows as workflows  # noqa: E402  (the workflow reader of the CI cache tests)

ROOT = Path(__file__).resolve().parent.parent
NOTES = ROOT / 'docs' / 'release-notes'
TAG = re.compile(r'^v(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)$')
COORDINATES = 'Resolve release coordinates'
CREATE = 'Create the GitHub Release with the digest, SBOMs and scan report'


def step(name):
    release = workflows.load('release.yml').jobs['release']
    return next(item for item in release.steps if item.fields.get('name') == name)


def bash_major():
    """The major version of the bash on PATH: the step needs 4 or later (${GITHUB_REPOSITORY,,}), as on
    the runner (ubuntu-24.04, bash 5); macOS ships 3.2."""
    version = subprocess.run(['bash', '-c', 'echo "${BASH_VERSINFO[0]}"'], capture_output=True, text=True).stdout
    return int(version.strip() or 0)


def git(directory, *args):
    subprocess.run(['git', '-C', str(directory), '-c', 'user.name=test', '-c', 'user.email=test@hookrelay.invalid',
                    '-c', 'commit.gpgsign=false', *args], check=True, capture_output=True, text=True)


class ReleaseNotesGateTest(unittest.TestCase):

    def setUp(self):
        self.work = Path(tempfile.mkdtemp(prefix='release-notes-'))
        self.repository = self.work / 'repository'
        self.repository.mkdir()
        git(self.repository, 'init', '-q', '-b', 'main')
        (self.repository / 'README.md').write_text('scratch\n')
        git(self.repository, 'add', 'README.md')
        git(self.repository, 'commit', '-q', '-m', 'scratch')
        git(self.repository, 'update-ref', 'refs/remotes/origin/main', 'HEAD')
        self.sha = subprocess.run(['git', '-C', str(self.repository), 'rev-parse', 'HEAD'],
                                  check=True, capture_output=True, text=True).stdout.strip()

    def tearDown(self):
        subprocess.run(['rm', '-rf', str(self.work)], check=True)

    def notes(self, tag, content):
        directory = self.repository / 'docs' / 'release-notes'
        directory.mkdir(parents=True, exist_ok=True)
        (directory / f'{tag}.md').write_text(content)

    def resolve(self, ref_type='tag', ref_name='v0.3.0', event='push', dry_run=''):
        if bash_major() < 4:
            self.skipTest('the release step needs bash 4 or later, as on the runner (CI runs it)')
        script = self.work / 'coordinates.sh'
        script.write_text(step(COORDINATES).run + '\n')
        output = self.work / 'github-output'
        output.write_text('')
        env = {'PATH': os.environ['PATH'], 'HOME': str(self.work), 'GITHUB_REPOSITORY': 'Lord-Lava/hookrelay',
               'GITHUB_EVENT_NAME': event, 'GITHUB_REF_TYPE': ref_type, 'GITHUB_REF_NAME': ref_name,
               'GITHUB_SHA': self.sha, 'GITHUB_OUTPUT': str(output), 'DRY_RUN': dry_run}
        result = subprocess.run(['bash', '--noprofile', '--norc', '-eo', 'pipefail', str(script)],
                                cwd=self.repository, env=env, capture_output=True, text=True)
        outputs = dict(line.split('=', 1) for line in output.read_text().splitlines() if '=' in line)
        return result, outputs

    # ==================== THE GATE ====================

    def test_givenTagWithoutNotes_whenCoordinatesResolved_thenReleaseRefusedBeforeAnythingIsBuilt(self):
        # When: no docs/release-notes/v0.3.0.md in the tagged commit
        result, outputs = self.resolve()

        # Then
        self.assertEqual(1, result.returncode, result.stdout)
        self.assertIn('::error::Release v0.3.0 has no release notes', result.stdout)
        self.assertIn('docs/release-notes/v0.3.0.md', result.stdout)
        self.assertEqual({}, outputs)

    def test_givenUnusableNotes_whenCoordinatesResolved_thenReleaseRefused(self):
        cases = {'an empty file': lambda: self.notes('v0.3.0', ''),
                 'a directory': lambda: (self.repository / 'docs' / 'release-notes' / 'v0.3.0.md').mkdir(parents=True),
                 'a symbolic link': lambda: (self.notes('v0.2.1', 'other notes\n'),
                                             (self.repository / 'docs' / 'release-notes' / 'v0.3.0.md').symlink_to('v0.2.1.md'))}
        for label, prepare in cases.items():
            with self.subTest(label):
                subprocess.run(['rm', '-rf', str(self.repository / 'docs')], check=True)
                prepare()

                # When
                result, _ = self.resolve()

                # Then
                self.assertEqual(1, result.returncode, label)
                self.assertIn('has no release notes', result.stdout)

    def test_givenTagWithNotes_whenCoordinatesResolved_thenTheNotesFileIsAnOutput(self):
        # Given
        self.notes('v0.3.0', '## Mandatory upgrade steps\n\nNone.\n')

        # When
        result, outputs = self.resolve()

        # Then
        self.assertEqual(0, result.returncode, result.stdout + result.stderr)
        self.assertEqual({'tag': 'v0.3.0', 'version': '0.3.0', 'publish': 'true', 'notes': 'docs/release-notes/v0.3.0.md',
                          'image': 'ghcr.io/lord-lava/hookrelay'}, outputs)

    def test_givenMalformedTag_whenCoordinatesResolved_thenRefusedBeforeTheNotesPathIsBuilt(self):
        for tag in ('v0.3', 'v01.3.0', 'v0.3.0-rc1', 'v0.3.0/../../x', 'x0.3.0'):
            with self.subTest(tag):
                # When
                result, outputs = self.resolve(ref_name=tag)

                # Then
                self.assertEqual(1, result.returncode, tag)
                self.assertIn('Release tags are vX.Y.Z', result.stdout)
                self.assertNotIn('release notes', result.stdout)
                self.assertEqual({}, outputs)

    def test_givenDryRunOnABranch_whenCoordinatesResolved_thenNoNotesAreRequired(self):
        # When
        result, outputs = self.resolve(ref_type='branch', ref_name='main', event='workflow_dispatch', dry_run='true')

        # Then
        self.assertEqual(0, result.returncode, result.stdout + result.stderr)
        self.assertEqual('false', outputs['publish'])
        self.assertEqual('', outputs['notes'])

    def test_givenDryRunOnATag_whenCoordinatesResolved_thenTheMissingNotesAreReportedEarly(self):
        # When: a maintainer's dry run of a tag fails for the same reason the release would
        result, _ = self.resolve(event='workflow_dispatch', dry_run='true')

        # Then
        self.assertEqual(1, result.returncode)
        self.assertIn('has no release notes', result.stdout)

    # ==================== THE RELEASE BODY ====================

    def test_givenCreateStep_whenRead_thenTheCommittedNotesPrecedeTheGeneratedOnes(self):
        # Given / When
        create = step(CREATE)

        # Then: the notes path comes from the coordinates step through env, never interpolated into run
        self.assertEqual('${{ steps.coordinates.outputs.notes }}', create.maps['env'].get('NOTES'))
        self.assertIn('--generate-notes --notes-file "$NOTES"', create.run)
        self.assertNotIn('${{', create.run)

    def test_givenReleaseWorkflow_whenRunScriptsRead_thenNoExpressionIsInterpolatedIntoAShell(self):
        # Given / When
        interpolated = [item.fields.get('name') or item.uses for job in workflows.load('release.yml').jobs.values()
                        for item in job.steps if '${{' in item.run]

        # Then: untrusted values reach run: blocks only through env
        self.assertEqual([], interpolated)

    # ==================== THE COMMITTED NOTES ====================

    def test_givenReleaseNotesDirectory_whenListed_thenEveryFileIsNamedForAReleaseTag(self):
        # Given / When
        names = sorted(path.name for path in NOTES.iterdir())

        # Then
        self.assertIn('v0.3.0.md', names)
        for name in names:
            self.assertRegex(name.removesuffix('.md'), TAG, name)
            self.assertTrue(name.endswith('.md'), name)

    def test_givenV030Notes_whenRead_thenTheyHoldTheMonitoringUpgradeStepsAndTheRestorePlaceholder(self):
        # Given / When
        text = (NOTES / 'v0.3.0.md').read_text(encoding='utf-8')

        # Then
        self.assertIn('## Mandatory upgrade steps', text)
        for required in ('alertmanager-smtp-password', 'alertmanager-heartbeat-url', 'grafana-admin-password',
                         'HOOKRELAY_ALERT_SMTP_PORT=465', 'HOOKRELAY_ALERT_HEARTBEAT_EGRESS=true',
                         'HOOKRELAY_ALERT_RECEIVER=email', 'HOOKRELAY_PG_VOLUME'):
            self.assertIn(required, text)
        self.assertIn('to confirm when that PR merges', text)
        self.assertNotRegex(text, r'https://hc-ping\.com/[0-9a-f-]{8,}')  # never a real ping URL


if __name__ == '__main__':
    unittest.main()
