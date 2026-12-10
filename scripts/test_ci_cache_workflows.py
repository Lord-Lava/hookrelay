"""Structure tests for the NVD and Trivy database caches of .github/workflows/.

They read the committed workflow files (standard library only: a small reader for the two-space
layout the workflows use) and pin the rules of docs/testing.md, "NVD and Trivy database caches":
only a push to main saves an nvd-db-v1- or trivy- entry, pull-request jobs never hold actions: write,
and the pull-request path still verifies the restored NVD database fail-closed (<= 24 h).
"""
import re
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
WORKFLOWS = ROOT / '.github' / 'workflows'
NVD_PATH = '~/.cache/hookrelay/nvd-data'
TRIVY_PATH = '~/.cache/hookrelay/trivy'
MAIN_PUSH = "github.event_name == 'push' && github.ref == 'refs/heads/main'"
RUN_SUFFIX = '${{ github.run_id }}-${{ github.run_attempt }}'
NVD_KEY = 'nvd-db-v1-${{ runner.os }}-' + RUN_SUFFIX
TRIVY_KEY = 'trivy-${{ runner.os }}-0.76.2-' + RUN_SUFFIX


def _strip_comment(value):
    return re.sub(r'\s+#.*$', '', value).strip()


def _block(lines, start, indent):
    """The lines after lines[start] that are blank or indented deeper than ``indent``."""
    block = []
    for line in lines[start + 1:]:
        if line.strip() and len(line) - len(line.lstrip(' ')) <= indent:
            break
        block.append(line)
    return block


def _mapping(lines, indent):
    """``key: value`` pairs at exactly ``indent`` spaces (comments and deeper lines ignored)."""
    pairs = {}
    for line in lines:
        match = re.fullmatch(' ' * indent + r'([A-Za-z0-9_-]+):(?: (.*))?', line)
        if match and not line.lstrip().startswith('#'):
            pairs[match.group(1)] = _strip_comment(match.group(2) or '')
    return pairs


class Step:
    """One ``- `` item of a job's steps: its scalar keys, its with/env maps and its run script."""

    def __init__(self, lines):
        lines = ['        ' + lines[0][8:]] + lines[1:]
        self.fields = {}
        self.maps = {'with': {}, 'env': {}}
        self.run = ''
        for index, line in enumerate(lines):
            match = re.fullmatch(r'        ([a-z-]+):(?: (.*))?', line)
            if not match:
                continue
            key, value = match.group(1), match.group(2)
            if key in self.maps:
                self.maps[key] = _mapping(_block(lines, index, 8), 10)
            elif key == 'run':
                body = _block(lines, index, 8) if value in ('|', '|-') else []
                self.run = value if value not in ('|', '|-') else '\n'.join(item.strip() for item in body).strip()
            else:
                self.fields[key] = _strip_comment(value or '')

    @property
    def uses(self):
        return self.fields.get('uses', '')

    @property
    def condition(self):
        return self.fields.get('if')


class Job:

    def __init__(self, name, lines):
        self.name = name
        self.lines = lines
        self.fields = _mapping(lines, 4)
        self.permissions = {}
        self.steps = []
        for index, line in enumerate(lines):
            if line == '    permissions:':
                self.permissions = _mapping(_block(lines, index, 4), 6)
            elif line == '    steps:':
                current = None
                for step_line in _block(lines, index, 4):
                    if step_line.startswith('      - '):
                        current = [step_line]
                        self.steps.append(current)
                    elif current is not None:
                        current.append(step_line)
        self.steps = [Step(step) for step in self.steps]

    @property
    def condition(self):
        value = self.fields.get('if')
        if value and value.startswith('${{') and value.endswith('}}'):
            value = value[3:-2].strip()
        return value

    @property
    def needs(self):
        text = ' '.join(line.strip() for line in self.lines if not line.lstrip().startswith('#'))
        match = re.search(r'\bneeds: (\[[^]]*]|[A-Za-z0-9_-]+)', text)
        return re.findall(r'[A-Za-z0-9_-]+', match.group(1)) if match else []


class Workflow:

    def __init__(self, path):
        self.path = path
        self.text = path.read_text(encoding='utf-8')
        lines = self.text.splitlines()
        top = {line.rstrip(':'): index for index, line in enumerate(lines) if re.fullmatch(r'[a-z]+:', line)}
        self.triggers = set(_mapping(_block(lines, top['on'], 0), 2))
        self.permissions = _mapping(_block(lines, top['permissions'], 0), 2)
        self.jobs = {}
        current = None
        for line in _block(lines, top['jobs'], 0):
            match = re.fullmatch(r'  ([A-Za-z0-9_-]+):', line)
            if match:
                current = self.jobs.setdefault(match.group(1), [])
            elif current is not None:
                current.append(line)
        self.jobs = {name: Job(name, job_lines) for name, job_lines in self.jobs.items()}


def load(name):
    return Workflow(WORKFLOWS / name)


def all_workflows():
    return {path.name: Workflow(path) for path in sorted(WORKFLOWS.glob('*.yml'))}


class CacheSaveTest(unittest.TestCase):

    # ==================== WHO SAVES ====================

    def test_givenEveryWorkflow_whenNvdOrTrivyCacheSaved_thenOnlyAPushOrRefreshOnMainSaves(self):
        # Given
        expected = {
            ('verify.yml', 'dependencies', NVD_KEY, MAIN_PUSH),
            ('verify.yml', 'image-scans', TRIVY_KEY,
             f"always() && steps.trivy-cache.outcome == 'success' && {MAIN_PUSH}"),
            ('nvd-refresh.yml', 'refresh', NVD_KEY, "github.ref == 'refs/heads/main'"),
        }

        # When
        saves = set()
        for file_name, workflow in all_workflows().items():
            for job in workflow.jobs.values():
                for step in job.steps:
                    path = step.maps['with'].get('path', '')
                    if NVD_PATH in path or TRIVY_PATH in path:
                        self.assertFalse(step.uses.startswith('actions/cache@'),
                                         f'{file_name}/{job.name}: actions/cache saves implicitly')
                    if step.uses.startswith('actions/cache/save@') and (NVD_PATH in path or TRIVY_PATH in path):
                        saves.add((file_name, job.name, step.maps['with']['key'], step.condition))

        # Then
        self.assertEqual(expected, saves)

    def test_givenNvdRefresh_whenTriggersRead_thenItNeverRunsForPullRequestsOrPushes(self):
        # When
        triggers = load('nvd-refresh.yml').triggers

        # Then
        self.assertEqual({'schedule', 'workflow_dispatch'}, triggers)

    def test_givenPullRequest_whenImageScansJobRuns_thenItStillRestoresMainsTrivyDatabase(self):
        # When
        restores = [step for step in load('verify.yml').jobs['image-scans'].steps
                    if step.uses.startswith('actions/cache/restore@') and step.maps['with'].get('path') == TRIVY_PATH]

        # Then
        self.assertEqual(1, len(restores))
        self.assertIsNone(restores[0].condition)
        self.assertEqual('trivy-${{ runner.os }}-0.76.2-', restores[0].maps['with']['restore-keys'])


class PermissionTest(unittest.TestCase):

    # ==================== ACTIONS: WRITE ====================

    def test_givenEveryWorkflow_whenPermissionsRead_thenOnlyThePruneJobsOnMainWriteActions(self):
        # Given: Release's call of verify.yml grants the ceiling that verify.yml's cache-prune requests
        expected = {
            ('verify.yml', 'cache-prune', f'!cancelled() && {MAIN_PUSH}'),
            ('nvd-refresh.yml', 'prune', "github.ref == 'refs/heads/main'"),
            ('release.yml', 'verify', None),
        }

        # When
        writers = set()
        for file_name, workflow in all_workflows().items():
            self.assertNotIn('actions', workflow.permissions, file_name)
            for job in workflow.jobs.values():
                if job.permissions.get('actions') == 'write':
                    writers.add((file_name, job.name, job.condition))

        # Then
        self.assertEqual(expected, writers)
        self.assertEqual('./.github/workflows/verify.yml', load('release.yml').jobs['verify'].fields['uses'])

    def test_givenVerifyAndNvdRefresh_whenPermissionsRead_thenEveryOtherJobStaysAtContentsRead(self):
        for file_name, prune_job in (('verify.yml', 'cache-prune'), ('nvd-refresh.yml', 'prune')):
            workflow = load(file_name)
            with self.subTest(file_name):
                # Then: the default for every job without its own block, and no other job asks for actions
                self.assertEqual({'contents': 'read'}, workflow.permissions)
                self.assertEqual({'contents': 'read', 'actions': 'write'}, workflow.jobs[prune_job].permissions)
                for job in workflow.jobs.values():
                    if job.name != prune_job:
                        self.assertNotIn('actions', job.permissions, job.name)

    def test_givenPullRequest_whenVerifyJobsRun_thenNoJobThatCanRunHoldsActionsWrite(self):
        # When
        jobs = load('verify.yml').jobs.values()

        # Then: a job with actions: write is skipped unless the event is a push to main
        for job in jobs:
            if job.permissions.get('actions') == 'write':
                self.assertIn("github.event_name == 'push'", job.condition, job.name)
                self.assertNotIn('||', job.condition, job.name)


class DependenciesJobTest(unittest.TestCase):

    def setUp(self):
        self.steps = load('verify.yml').jobs['dependencies'].steps

    def _steps(self, condition):
        return [(index, step) for index, step in enumerate(self.steps) if step.condition == condition]

    # ==================== PULL REQUEST PATH ====================

    def test_givenPullRequest_whenDependenciesJobRuns_thenVerifiesFailClosedWithin24HoursThenScansWithoutUpdate(self):
        # When
        (verify_index, verify), (scan_index, scan) = self._steps("github.event_name == 'pull_request'")

        # Then
        self.assertLess(verify_index, scan_index)
        self.assertEqual('python3 scripts/nvd-cache.py verify --data-dir "$HOME/.cache/hookrelay/nvd-data" '
                         '--max-age-hours 24', verify.run)
        self.assertEqual({'HOOKRELAY_DEPENDENCY_CHECK_AUTO_UPDATE': "'false'"}, scan.maps['env'])
        self.assertIn('dependencyCheckAnalyze --rerun-tasks', scan.run)

    def test_givenPullRequest_whenDependenciesJobRuns_thenNoStepItRunsSeesTheNvdKey(self):
        # Then
        for step in self.steps:
            if step.condition in (None, "github.event_name == 'pull_request'"):
                self.assertNotIn('NVD_API_KEY', step.maps['env'], step.fields.get('name'))

    # ==================== OTHER EVENTS ====================

    def test_givenOtherEvents_whenDependenciesJobRuns_thenUpdatesThenSavesOnMainThenScansThatDatabase(self):
        # When
        (update_index, update), (scan_index, scan) = self._steps("github.event_name != 'pull_request'")
        ((save_index, save),) = self._steps(MAIN_PUSH)

        # Then
        self.assertLess(update_index, save_index)
        self.assertLess(save_index, scan_index)
        self.assertIn('scripts/nvd-refresh.sh', update.run)
        self.assertEqual({'NVD_API_KEY': '${{ secrets.NVD_API_KEY }}'}, update.maps['env'])
        self.assertTrue(save.uses.startswith('actions/cache/save@'))
        self.assertEqual({'HOOKRELAY_DEPENDENCY_CHECK_AUTO_UPDATE': "'false'"}, scan.maps['env'])
        self.assertIn('dependencyCheckAnalyze --rerun-tasks', scan.run)

    def test_givenBothWorkflows_whenTheNvdDatabaseIsRefreshed_thenBothUseTheSharedScript(self):
        for file_name, job in (('verify.yml', 'dependencies'), ('nvd-refresh.yml', 'refresh')):
            workflow = load(file_name)
            with self.subTest(file_name):
                # Then
                self.assertNotIn('dependencyCheckUpdate', workflow.text)
                self.assertNotIn('nvd-cache.py stamp', workflow.text)
                self.assertEqual(1, sum('scripts/nvd-refresh.sh' in step.run for step in workflow.jobs[job].steps))

    def test_givenBuildScript_whenRead_thenDependencyCheckGatesAreUnchanged(self):
        # When
        build = (ROOT / 'backend' / 'build.gradle.kts').read_text(encoding='utf-8')

        # Then
        self.assertIn('failOnError = true', build)
        self.assertIn('failBuildOnCVSS = 7.0F', build)


DATA_DIR = '$HOME/' + NVD_PATH.removeprefix('~/')
DATA_DIR_ASSIGNMENT = re.compile(r'HOOKRELAY_DEPENDENCY_CHECK_DATA_DIR="([^"]*)"')
DATA_DIR_ARGUMENT = re.compile(r'--data-dir "([^"]*)"')


def _trivy_scan_steps():
    return [step for step in load('verify.yml').jobs['image-scans'].steps
            if 'scan-containers.sh' in step.run or 'scan-deploy-images.sh' in step.run]


# The jobs that took over the former image job's steps (images builds, the other three verify and scan);
# none of them may soften a gate.
IMAGE_JOBS = ('images', 'image-smoke', 'image-topology', 'image-scans', 'frontend-e2e')


class GateStrengthTest(unittest.TestCase):

    # ==================== NO SOFT GATES ====================

    def test_givenGateJobsAndTrivyScans_whenRead_thenNoneSetsContinueOnError(self):
        # Given
        verify = load('verify.yml')
        refresh = load('nvd-refresh.yml').jobs['refresh']
        trivy_scans = _trivy_scan_steps()
        self.assertGreaterEqual(len(trivy_scans), 5)

        # Then
        for job in (verify.jobs['dependencies'], refresh, *(verify.jobs[name] for name in IMAGE_JOBS)):
            self.assertNotIn('continue-on-error', job.fields, job.name)
        for name in IMAGE_JOBS:
            for step in verify.jobs[name].steps:
                self.assertNotIn('continue-on-error', step.fields, f'{name}: {step.fields.get("name")}')
        for job in (verify.jobs['dependencies'], refresh):
            for step in job.steps:
                self.assertNotIn('continue-on-error', step.fields, f'{job.name}: {step.fields.get("name")}')
        for step in trivy_scans:
            self.assertNotIn('continue-on-error', step.fields, step.fields.get('name'))

    # ==================== ONE DATABASE ====================

    def test_givenDependenciesJob_whenRead_thenVerifyUpdateAndBothScansUseTheRestoredAndSavedDirectory(self):
        # Given
        steps = load('verify.yml').jobs['dependencies'].steps
        nvd_cache_steps = [step for step in steps if step.maps['with'].get('path') == NVD_PATH]
        gradle_or_verify = [step for step in steps
                            if 'nvd-refresh.sh' in step.run or 'dependencyCheckAnalyze' in step.run
                            or 'nvd-cache.py' in step.run]

        # Then
        self.assertEqual(2, len(nvd_cache_steps))
        self.assertEqual(4, len(gradle_or_verify))
        for step in gradle_or_verify:
            name = step.fields.get('name')
            self.assertNotIn('HOOKRELAY_DEPENDENCY_CHECK_DATA_DIR', step.maps['env'], name)
            directories = DATA_DIR_ASSIGNMENT.findall(step.run) + DATA_DIR_ARGUMENT.findall(step.run)
            self.assertEqual([DATA_DIR], directories, name)

    def test_givenNvdRefresh_whenRead_thenTheUpdateUsesTheRestoredAndSavedDirectory(self):
        # Given
        steps = load('nvd-refresh.yml').jobs['refresh'].steps
        (update,) = [step for step in steps if 'nvd-refresh.sh' in step.run]

        # Then
        self.assertEqual(2, sum(step.maps['with'].get('path') == NVD_PATH for step in steps))
        self.assertNotIn('HOOKRELAY_DEPENDENCY_CHECK_DATA_DIR', update.maps['env'])
        self.assertEqual([DATA_DIR], DATA_DIR_ASSIGNMENT.findall(update.run))


class PruneJobTest(unittest.TestCase):

    # ==================== PRUNE WIRING ====================

    def test_givenVerify_whenCachePruneRuns_thenItFollowsBothSavesAndPrunesExactlyTheirKeys(self):
        # Given
        workflow = load('verify.yml')
        prune = workflow.jobs['cache-prune']
        nvd, trivy = [step for step in prune.steps if 'ci-cache-prune.py' in step.run]

        # Then
        self.assertEqual({'dependencies', 'image-scans'}, set(prune.needs))
        self.assertNotIn('cache-prune', workflow.jobs['build'].needs)
        self.assertEqual(NVD_KEY, nvd.maps['env']['NVD_SAVED_KEY'])
        self.assertEqual(TRIVY_KEY, trivy.maps['env']['TRIVY_SAVED_KEY'])
        self.assertEqual(NVD_KEY.removesuffix(RUN_SUFFIX), nvd.maps['env']['NVD_PREFIX'])
        self.assertEqual(TRIVY_KEY.removesuffix(RUN_SUFFIX), trivy.maps['env']['TRIVY_PREFIX'])
        for step in (nvd, trivy):
            self.assertEqual('${{ github.token }}', step.maps['env']['GITHUB_TOKEN'])
        self.assertEqual('python3 scripts/ci-cache-prune.py --prefix "$NVD_PREFIX" --saved-key "$NVD_SAVED_KEY"',
                         nvd.run)
        self.assertEqual('python3 scripts/ci-cache-prune.py --prefix "$TRIVY_PREFIX" --saved-key "$TRIVY_SAVED_KEY"',
                         trivy.run)

    def test_givenVerify_whenTheNvdPruneFails_thenTheTrivyPruneStillRuns(self):
        # Given
        nvd, trivy = [step for step in load('verify.yml').jobs['cache-prune'].steps if 'ci-cache-prune.py' in step.run]

        # Then: separate steps, the second one not skipped by a failure of the first
        self.assertIsNone(nvd.condition)
        self.assertEqual('${{ !cancelled() }}', trivy.condition)

    def test_givenNvdRefresh_whenPruneRuns_thenItFollowsTheRefreshAndPrunesItsKey(self):
        # Given
        prune = load('nvd-refresh.yml').jobs['prune']
        (step,) = [step for step in prune.steps if 'ci-cache-prune.py' in step.run]

        # Then
        self.assertEqual(['refresh'], prune.needs)
        self.assertEqual(NVD_KEY, step.maps['env']['NVD_SAVED_KEY'])
        self.assertEqual(NVD_KEY.removesuffix(RUN_SUFFIX), step.maps['env']['NVD_PREFIX'])


if __name__ == '__main__':
    unittest.main()
