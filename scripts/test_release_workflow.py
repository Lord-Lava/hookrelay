"""Tests for the release notes of .github/workflows/release.yml (docs/release-process.md, "Release notes").

Every release tag vX.Y.Z needs a committed, non-empty docs/release-notes/<tag>.md without the
placeholder marker, checked by scripts/check-release-notes.sh twice: in the job release-notes, which
Verify needs, so before every gate and build, and again in the release job's step "Resolve release
coordinates" before the release build. The step "Create the GitHub Release" passes the file with
--generate-notes, so GitHub puts it in front of the generated list of pull requests. The steps' own
scripts run here in a scratch Git repository (bash, as the runner's `shell: bash`); standard library
only.
"""
import os
import re
import shutil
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
NOTES_JOB_STEP = "Require the tag's committed release notes"
CHECK_SCRIPT = ROOT / 'scripts' / 'check-release-notes.sh'
CREATE = 'Create the GitHub Release with the digest, SBOMs and scan report'


def step(name, job='release'):
    steps = workflows.load('release.yml').jobs[job].steps
    return next(item for item in steps if item.fields.get('name') == name)


def release_version(path):
    """The (major, minor, patch) of a notes file named for its release tag."""
    return tuple(int(part) for part in TAG.match(path.name.removesuffix('.md')).groups())


def unconditioned_placeholders(text):
    """Every **Placeholder in text that does not say when it is removed ("**Placeholder, to remove once
    ..."), scanned over the whole text so one line cannot hide a bare marker behind a conditioned one."""
    return re.findall(r'\*\*Placeholder(?!, to remove once )', text)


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
        (self.repository / 'scripts').mkdir()
        (self.repository / 'scripts' / 'check-release-notes.sh').write_bytes(CHECK_SCRIPT.read_bytes())
        (self.repository / 'scripts' / 'check-release-notes.sh').chmod(0o755)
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
        return self.run_step(step(COORDINATES), ref_type, ref_name, event, dry_run)

    def notes_job(self, ref_type='tag', ref_name='v0.3.0', event='push', dry_run=''):
        result, _ = self.run_step(step(NOTES_JOB_STEP, job='release-notes'), ref_type, ref_name, event, dry_run)
        return result

    def run_step(self, workflow_step, ref_type, ref_name, event, dry_run):
        script = self.work / 'step.sh'
        script.write_text(workflow_step.run + '\n')
        output = self.work / 'github-output'
        output.write_text('')
        env = {'PATH': os.environ['PATH'], 'HOME': str(self.work), 'GITHUB_REPOSITORY': 'Lord-Lava/hookrelay',
               'GITHUB_EVENT_NAME': event, 'GITHUB_REF_TYPE': ref_type, 'GITHUB_REF_NAME': ref_name,
               'GITHUB_SHA': self.sha, 'GITHUB_OUTPUT': str(output), 'DRY_RUN': dry_run}
        result = subprocess.run(['bash', '--noprofile', '--norc', '-eo', 'pipefail', str(script)],
                                cwd=self.repository, env=env, capture_output=True, text=True)
        outputs = dict(line.split('=', 1) for line in output.read_text().splitlines() if '=' in line)
        return result, outputs

    # ==================== THE EARLY GATE (job release-notes, before Verify) ====================

    def test_givenReleaseWorkflow_whenJobsRead_thenVerifyAndTheReleaseWaitForTheNotesJob(self):
        # Given / When
        jobs = workflows.load('release.yml').jobs

        # Then: Verify (every gate and build) needs the notes job, the release needs Verify
        self.assertEqual(['release-notes'], jobs['verify'].needs)
        self.assertEqual(['verify'], jobs['release'].needs)
        self.assertEqual([], jobs['release-notes'].needs)

    def test_givenNotesJob_whenRead_thenItHoldsContentsReadOnlyAndAPinnedCheckout(self):
        # Given / When
        job = workflows.load('release.yml').jobs['release-notes']
        checkout = job.steps[0]

        # Then
        self.assertEqual({'contents': 'read'}, job.permissions)
        self.assertRegex(checkout.uses, r'^actions/checkout@[0-9a-f]{40}$')
        self.assertEqual('false', checkout.maps['with'].get('persist-credentials'))
        self.assertEqual('scripts/check-release-notes.sh "$GITHUB_REF_NAME"', step(NOTES_JOB_STEP, 'release-notes').run.splitlines()[-1])

    def test_givenTagWithoutNotes_whenNotesJobRuns_thenTheRunStopsBeforeVerify(self):
        # When
        result = self.notes_job()

        # Then
        self.assertEqual(1, result.returncode, result.stdout)
        self.assertIn('::error::Release v0.3.0 has no release notes', result.stdout)

    def test_givenNotesWithAPlaceholder_whenEitherCheckRuns_thenRefused(self):
        # Given: the marker of text still to be written (docs/release-process.md, Release notes)
        self.notes('v0.3.0', '## Mandatory upgrade steps\n\n**Placeholder, to confirm when that PR merges:** x\n')

        # When
        job = self.notes_job()

        # Then
        self.assertEqual(1, job.returncode, job.stdout)
        self.assertIn('still holds a placeholder', job.stdout)
        if bash_major() >= 4:
            coordinates, outputs = self.resolve()
            self.assertEqual(1, coordinates.returncode, coordinates.stdout)
            self.assertIn('still holds a placeholder', coordinates.stdout)
            self.assertEqual({}, outputs)

    def test_givenTagWithNotes_whenNotesJobRuns_thenPassed(self):
        # Given
        self.notes('v0.3.0', '## Mandatory upgrade steps\n\nNone.\n')

        # When
        result = self.notes_job()

        # Then
        self.assertEqual(0, result.returncode, result.stdout + result.stderr)
        self.assertIn('Release notes of v0.3.0: docs/release-notes/v0.3.0.md', result.stdout)

    def test_givenBranchOrMalformedTag_whenNotesJobRuns_thenBranchesPassAndMalformedTagsFail(self):
        # When / Then
        self.assertEqual(0, self.notes_job(ref_type='branch', ref_name='main', event='workflow_dispatch').returncode)
        for tag in ('v0.3', 'v0.3.0-rc1', 'v0.3.0/../../x'):
            with self.subTest(tag):
                result = self.notes_job(ref_name=tag)
                self.assertEqual(1, result.returncode, tag)
                self.assertIn('Release tags are vX.Y.Z', result.stdout)

    # ==================== THE SECOND GATE (release job, before the release build) ====================

    def test_givenTagWithoutNotes_whenCoordinatesResolved_thenTheReleaseJobStopsBeforeItsBuild(self):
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

    def test_givenCommittedNotes_whenChecked_thenOnlyTheNextReleaseMayWaitOnAPlaceholder(self):
        # Given: oldest first; docs/release-process.md lets text that depends on unmerged work start with
        # **Placeholder, which the release refuses until it is final (decision 61: the newest notes only,
        # and only a conditioned one)
        paths = sorted(NOTES.glob('*.md'), key=release_version)
        for path in paths:
            with self.subTest(path.name):
                # When: the script the workflow runs, from the repository root
                result = subprocess.run([str(CHECK_SCRIPT), path.name.removesuffix('.md')], cwd=ROOT,
                                        capture_output=True, text=True)

                # Then: every earlier release's notes are final; the newest passes, or is refused for
                # placeholders alone, every one of which says when it is removed
                if path != paths[-1] or result.returncode == 0:
                    self.assertEqual(0, result.returncode, result.stdout)
                    continue
                self.assertIn('still holds a placeholder', result.stdout)
                self.assertEqual([], unconditioned_placeholders(path.read_text(encoding='utf-8')))

    def test_givenPlaceholderTexts_whenScanned_thenOnlyThoseWithoutTheirRemovalConditionAreFound(self):
        cases = {
            'a conditioned placeholder': ('**Placeholder, to remove once v0.3.1 is published:** x\n', 0),
            'a bare placeholder': ('**Placeholder:** x\n', 1),
            'both on one line (ops final re-check)':
                ('**Placeholder, to remove once v0.3.1 is published:** x **Placeholder** y\n', 1),
            'a bare one on the next line': ('**Placeholder, to remove once v0.3.1 is published.**\n**Placeholder\n', 1),
            'none': ('## Mandatory upgrade steps\n\nNone.\n', 0),
        }
        for label, (text, found) in cases.items():
            with self.subTest(label):
                # When / Then: the whole text is scanned, not line by line
                self.assertEqual(found, len(unconditioned_placeholders(text)))

    def test_givenReleasedTags_whenNotesRead_thenNoReleasedNotesHoldAPlaceholder(self):
        # Given: the tags of this clone; a CI checkout has none, so the check needs a local clone
        listed = subprocess.run(['git', '-C', str(ROOT), 'tag', '-l', 'v*'], capture_output=True, text=True,
                                check=False) if shutil.which('git') else None
        tags = set(listed.stdout.split()) if listed is not None and listed.returncode == 0 else set()
        if not tags:
            self.skipTest('no git or no release tags in this clone')

        # When
        held = [path.name for path in NOTES.glob('*.md')
                if path.name.removesuffix('.md') in tags and '**Placeholder' in path.read_text(encoding='utf-8')]

        # Then: a released tag's notes are final
        self.assertEqual([], held)

    def test_givenV030Notes_whenRead_thenTheyHoldTheUpgradeStepsOfMonitoringAndOfTheRestore(self):
        # Given / When
        text = (NOTES / 'v0.3.0.md').read_text(encoding='utf-8')

        # Then
        self.assertIn('## Mandatory upgrade steps', text)
        for required in ('alertmanager-smtp-password', 'alertmanager-heartbeat-url', 'grafana-admin-password',
                         'HOOKRELAY_ALERT_SMTP_PORT=465', 'HOOKRELAY_ALERT_HEARTBEAT_EGRESS=true',
                         'HOOKRELAY_ALERT_RECEIVER=email',
                         "echo 'HOOKRELAY_PG_VOLUME=hookrelay-prod_postgres_data' >> deploy/.env.prod",
                         'echo "HOOKRELAY_HOST_NAME=$(uname -n)" >> deploy/.env.prod',
                         # The dashboard's first deployment (step F.3) and the way back to v0.2.1 (review of PR #95)
                         'echo "HOOKRELAY_FRONTEND_IMAGE=$(cat deploy/frontend-image-digest.txt)" >> deploy/.env.prod',
                         'HOOKRELAY_CONSOLE_ENABLED=true', 'HOOKRELAY_CONSOLE_ENABLED=false',
                         'Reload the firewall from the older checkout',
                         # The checks: production simple, beta on a schedule (maintainer, 2026-12-12)
                         'period 5 minutes, grace 10 minutes', '`*/5 4-18 * * *`'):
            self.assertIn(required, text)
        self.assertNotIn('**Placeholder', text)

    def test_givenV031Notes_whenRead_thenTheyCheckThePingUrlRenderTheDerivedSecretAndProveItOnTheBetaHost(self):
        # Given / When
        text = (NOTES / 'v0.3.1.md').read_text(encoding='utf-8')
        steps = ' '.join(text.split('## Changes', 1)[0].split())  # the text as one line, whatever its wrapping

        # Then: the derived /fail URL needs a render with this release's script before deploy.sh (decision 47)
        self.assertTrue(text.startswith('## Mandatory upgrade steps\n'))
        self.assertNotIn('None.', steps)
        for required in ('deploy/bin/unlock.sh', 'alertmanager-heartbeat-fail-url', 'alertmanager-heartbeat-url',
                         'no new secret in the store', 'Prove the failure signal on the beta host', 'step 0 of E7',
                         'Rolling back to v0.3.0 needs nothing'):
            self.assertIn(required, steps)
        # the stored ping URL is checked in the store before the checkout, never printed
        check = steps.index('Before the checkout, check the stored ping URL')
        self.assertLess(check, steps.index('Deploy this release with `deploy/bin/unlock.sh`'))
        for required in ('sops edit', "ends with the check's UUID or slug", 'Never print the value'):
            self.assertIn(required, steps)
        self.assertIn('HookRelayAlertEmailFailing', text)
        self.assertNotIn('**Placeholder', text)
        self.assertNotRegex(text, r'https://hc-ping\.com/[0-9a-f-]{8,}')  # never a real ping URL

    def test_givenV040Notes_whenRead_thenTheyReloadTheFirewallAndKeepKeycloakSmtpOffUntilEnabled(self):
        # Given / When
        text = (NOTES / 'v0.4.0.md').read_text(encoding='utf-8')
        flat = ' '.join(text.split())  # the text as one line, whatever its wrapping
        keycloak = flat.split("## Keycloak's email through Resend's SMTP relay", 1)

        # Then: the 465-only chain needs the reload before deploy.sh (D-A25), and nothing turns SMTP on
        self.assertTrue(text.startswith('## Mandatory upgrade steps\n'))
        self.assertEqual(2, len(keycloak), "no section on Keycloak's email")
        self.assertLess(flat.index('systemctl reload hookrelay-egress'), flat.index('## Keycloak'))
        self.assertIn('from_kc_egress', keycloak[0])
        for required in ('TCP 465 only', 'KEYCLOAK_SMTP_ENABLED=false', 'smtp.resend.com',
                         'refuses it in production', 'notify.<HOOKRELAY_ENVIRONMENT>.<domain>',
                         'keeps it off through all of R9.2', "decision 47's `/fail` signal",
                         '"Forgot password" follows SMTP', '120 s', 'CVE-2026-91403', 'Going back to v0.3.x'):
            self.assertIn(required, keycloak[1])
        # the timing of staging's window is the maintainer's: after R9.2, not only after its game day
        self.assertNotIn('after the game day', keycloak[1])

    def test_givenV040Notes_whenGoingBackRead_thenOneOrderedProcedureTurnsSmtpOffFirstAndRemovesTheNewSettings(self):
        # Given: Keycloak's SMTP and transactional email both ship in v0.4.0, so the way back is one
        # procedure (review of the rebase): Keycloak's SMTP off on this release first, which needs the
        # email settings still in place; then what v0.3.x does not know; then the older checkout
        text = (NOTES / 'v0.4.0.md').read_text(encoding='utf-8')
        flat = ' '.join(text.split())
        sections = flat.split('## Going back to v0.3.x')

        # When
        back = sections[-1]

        # Then: exactly one such section, the last one, with every step in that order
        self.assertEqual(2, len(sections), 'one "## Going back to v0.3.x" section')
        self.assertNotIn('\n## ', text.split('## Going back to v0.3.x', 1)[1])
        order = [back.index(step) for step in (
            'KEYCLOAK_SMTP_ENABLED=false', 'configure-realm.sh', 'HOOKRELAY_EMAIL_', 'KEYCLOAK_SMTP_REPLY_TO',
            'resend-api-key', 'Check out the older release', 'deploy.sh --rollback')]
        self.assertEqual(sorted(order), order)
        # the settings go and the older release comes without a pause: a scheduled job in between would
        # fail on compose.prod.yml's required HOOKRELAY_EMAIL_ENABLED
        self.assertIn('without a pause', back)
        # the other places point to it instead of giving steps of their own
        for part in sections[:-1]:
            self.assertNotIn('first remove the `HOOKRELAY_EMAIL_*` lines', part)
            self.assertNotIn('On a host with SMTP on, first set', part)

    def test_givenV031Published_whenV040NotesChecked_thenTheyPassTheReleaseCheck(self):
        # Given: v0.3.1, the release with decision 47's /fail signal, is published, so the v0.4.0 notes
        # wait on nothing (decisions 60 and 61) and name it instead of a planned version
        text = (NOTES / 'v0.4.0.md').read_text(encoding='utf-8')

        # When: the script the workflow runs, from the repository root
        result = subprocess.run([str(CHECK_SCRIPT), 'v0.4.0'], cwd=ROOT, capture_output=True, text=True)

        # Then
        self.assertEqual(0, result.returncode, result.stdout)
        self.assertNotIn('**Placeholder', text)
        self.assertNotIn('planned: v0.3.1', text)
        self.assertIn("v0.3.1, which brought decision 47's `/fail` signal", text)
        # v0.3.2 is the last v0.3.x release before the email merge (D-E72), so the notes name it too
        self.assertIn('(v0.3.2,\n  the last v0.3.x release)', text)


if __name__ == '__main__':
    unittest.main()
