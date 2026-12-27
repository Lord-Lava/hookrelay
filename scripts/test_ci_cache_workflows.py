"""Structure tests for the CI caches of .github/workflows/.

They read the committed workflow files (standard library only: a small reader for the two-space
layout the workflows use) and pin the rules of docs/testing.md, "NVD and Trivy database caches":
only a push to main saves an nvd-db-v1- or trivy- entry, pull-request jobs never hold actions: write,
and the pull-request path still verifies the restored NVD database fail-closed (<= 24 h). They also
pin the Gradle dependency cache and the backend image build's dependency seed (docs/testing.md,
"Caches"): only the warm-up job saves the Gradle cache, the seed is a copy of the restored cache that
no other source can fill, and nothing disables Gradle's dependency verification or locking.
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


def _flow_keys(value):
    """The top-level items of a flow sequence ([a, b]) or the keys of a flow mapping ({a: x, b: y})."""
    inner, items, depth, current = value.strip()[1:-1], [], 0, ''
    for character in inner + ',':
        if character in '[{':
            depth += 1
        elif character in ']}':
            depth -= 1
        if character == ',' and depth == 0:
            items.append(current.strip())
            current = ''
        else:
            current += character
    keys = [item.split(':', 1)[0] if value.strip().startswith('{') else item for item in items if item]
    return {key.strip().strip('\'"') for key in keys}


def _triggers(lines):
    """The events of a workflow's on: key in any form: a scalar (on: push), a flow sequence or mapping
    (on: [push, x], on: {push: ...}), a block sequence (- push) or a mapping (push:), the key quoted
    or not."""
    for index, line in enumerate(lines):
        match = re.fullmatch(r'(?:on|"on"|\'on\'):(?: (.*))?', line)
        if not match:
            continue
        value = _strip_comment(match.group(1) or '')
        if value.startswith(('[', '{')):
            return _flow_keys(value)
        if value:
            return {value.strip('\'"')}
        block = _block(lines, index, 0)
        items = set(_mapping(block, 2))
        items |= {_strip_comment(item[4:]).strip('\'"') for item in block if item.startswith('  - ')}
        return items
    raise KeyError('the workflow has no on: key')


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

    def __init__(self, path, text=None):
        self.path = path
        self.text = path.read_text(encoding='utf-8') if text is None else text
        lines = self.text.splitlines()
        top = {line.rstrip(':'): index for index, line in enumerate(lines) if re.fullmatch(r'[a-z]+:', line)}
        self.triggers = _triggers(lines)
        # A scalar (permissions: write-all) is kept as one entry, so no check reads it as read-only.
        scalar = next((match.group(1) for line in lines if (match := re.fullmatch(r'permissions: (\S.*)', line))), None)
        self.permissions = {'(scalar)': _strip_comment(scalar)} if scalar else _mapping(_block(lines, top['permissions'], 0), 2)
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


class TriggerReaderTest(unittest.TestCase):

    def test_givenTriggersInEveryForm_whenRead_thenEveryEventFound(self):
        # Given: a scalar, a flow sequence, a flow mapping, a block sequence, a mapping and a quoted key
        forms = {
            'on: push\n': {'push'},
            'on: [push, pull_request_target]  # comment\n': {'push', 'pull_request_target'},
            "on: {push: {branches: [main]}, 'workflow_run': {workflows: [x]}}\n": {'push', 'workflow_run'},
            'on:\n  - push\n  - issue_comment\n': {'push', 'issue_comment'},
            'on:\n  push:\n    branches: [main]\n  schedule:\n    - cron: x\n': {'push', 'schedule'},
            '"on":\n  workflow_dispatch:\n': {'workflow_dispatch'},
        }
        for block, events in forms.items():
            with self.subTest(block):
                # When
                workflow = Workflow(WORKFLOWS / 'x.yml', f'name: x\n{block}permissions:\n  contents: read\njobs:\n  a:\n    runs-on: x\n')

                # Then
                self.assertEqual(events, workflow.triggers)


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



# ==================== GRADLE DEPENDENCY CACHE AND THE IMAGE BUILD'S SEED ====================

BACKEND = ROOT / 'backend'
GRADLE_PATH = '~/.gradle/caches/modules-2'
GRADLE_KEY = ("gradle-dependencies-${{ runner.os }}-${{ hashFiles('backend/gradle.lockfile', "
              "'backend/buildscript-gradle.lockfile', 'backend/settings-gradle.lockfile', "
              "'backend/gradle/libs.versions.toml', 'backend/gradle/verification-metadata.xml') }}")
GRADLE_RESTORE_KEYS = 'gradle-dependencies-${{ runner.os }}-'
SEED_RUN = 'scripts/gradle-seed.sh "$RUNNER_TEMP/gradle-seed"'
SEED_CONTEXT = '--build-context gradle-seed="$RUNNER_TEMP/gradle-seed"'
# The jobs that build backend/Dockerfile seeded, once each. The release image and the nightly
# restore drill and documentation quickstart build it unseeded, from an empty Gradle home, and so does the
# marketing capture, which a person starts now and then.
SEEDED_BUILDS = (('verify.yml', 'images'),)
UNSEEDED_BUILDS = ['marketing-screenshots.yml/capture',
                   'nightly.yml/docs-quickstart',
                   'nightly.yml/restore-drill',
                   'release.yml/release']
RELEASE_BUILD = 'scripts/docker-build-ci.sh release-image-build'
# A write to the runner's Gradle home (or a pointer to another cache) by anything but the restore.
GRADLE_HOME_WRITE = re.compile(r'(?:~|\$HOME|\$\{HOME\})/\.gradle|GRADLE_USER_HOME|GRADLE_RO_DEP_CACHE')
GRADLE_RUN = re.compile(r'\./gradlew|scripts/gradle-ci\.sh')
# Anything that weakens dependency verification or locking, or hides a failed resolution
# (AGENTS.md sections 4.3, 4.4 and 5).
WEAKENING = (
    re.compile(r'--dependency-verification[= ]+(?!strict\b)'),
    re.compile(r'(?<![\w-])-F\s*(?:off|lenient)\b'),
    re.compile(r'org\.gradle\.dependency\.verification'),
    re.compile(r'[Dd]ependencyVerificationMode'),
    re.compile(r'--offline\b'),
    re.compile(r'--write-verification-metadata\b'),
    re.compile(r'--(?:write|update)-locks\b'),
    re.compile(r'LockMode\.LENIENT'),
    re.compile(r'ignoredDependencies'),
)
TRUST_RULE = re.compile(r'<\s*(trusted-artifacts|trust|also-trust|trusted-keys?|ignored-keys?)\b')
# Files whose Gradle invocations or settings could weaken verification for an image or CI build.
GUARDED_FILES = ('backend/Dockerfile', 'backend/gradle.properties', 'backend/build.gradle.kts',
                 'backend/settings.gradle.kts', 'scripts/gradle-ci.sh', 'scripts/gradle-seed.sh',
                 'scripts/docker-build-ci.sh', 'scripts/nvd-refresh.sh')


def _all_with_values(step):
    return list(step.maps['with'].values()) + list(step.maps['env'].values())


def gradle_cache_violations(workflows):
    """Who may save the Gradle cache and what may supply the seed, over every workflow."""
    violations = []
    for file_name, workflow in workflows.items():
        for job in workflow.jobs.values():
            for step in job.steps:
                where = f'{file_name}/{job.name}: {step.fields.get("name") or step.uses}'
                path = step.maps['with'].get('path', '')
                if 'gradle-seed' in path:
                    violations.append(f'{where}: an action fills or saves the seed')
                if GRADLE_PATH not in path:
                    continue
                if step.uses.startswith('actions/cache@'):
                    violations.append(f'{where}: actions/cache saves the Gradle cache implicitly')
                if step.uses.startswith('actions/cache/save@'):
                    if (file_name, job.name) != ('verify.yml', 'gradle-dependencies'):
                        violations.append(f'{where}: only the warm-up job saves the Gradle cache')
                    elif step.maps['with'].get('key') != '${{ steps.gradle-cache.outputs.cache-primary-key }}':
                        violations.append(f'{where}: the warm-up saves another key than it restored')
                if step.uses.startswith('actions/cache/restore@') and (
                        step.maps['with'].get('key') != GRADLE_KEY
                        or step.maps['with'].get('restore-keys') != GRADLE_RESTORE_KEYS):
                    violations.append(f'{where}: the Gradle cache is restored under another key')
    return violations


def _commands(run):
    """The shell commands of a run script, continuation lines joined."""
    return [line.strip() for line in run.replace('\\\n', ' ').splitlines() if line.strip()]


def seed_violations(workflow, job_name):
    """The seed of one backend image build: a copy of the restored cache, taken before any Gradle run."""
    steps = workflow.jobs[job_name].steps
    restores = [index for index, step in enumerate(steps)
                if step.uses.startswith('actions/cache/restore@') and step.maps['with'].get('path') == GRADLE_PATH]
    seeds = [index for index, step in enumerate(steps) if step.run == SEED_RUN]
    builds = [index for index, step in enumerate(steps)
              if any(SEED_CONTEXT in command for command in _commands(step.run))]
    if len(restores) != 1 or len(seeds) != 1 or len(builds) != 1:
        return [f'{job_name}: expected one restore, one seed copy and one seeded build, '
                f'found {len(restores)}, {len(seeds)} and {len(builds)}']
    (restore,), (seed,), (build,) = restores, seeds, builds
    violations = []
    if not restore < seed < build:
        violations.append(f'{job_name}: the seed is not copied between the restore and the build')
    for index in (restore, seed):
        if steps[index].condition is not None:
            violations.append(f'{job_name}: step {index} is conditional')
    restored = steps[restore].maps['with']
    if restored.get('key') != GRADLE_KEY or restored.get('restore-keys') != GRADLE_RESTORE_KEYS:
        violations.append(f'{job_name}: the seed comes from another cache key')
    for index, step in enumerate(steps):
        mentions = 'gradle-seed' in step.run or any('gradle-seed' in value for value in _all_with_values(step))
        if mentions and index not in (seed, build):
            violations.append(f'{job_name}: step {index} ({step.fields.get("name")}) touches the seed')
        if index < seed and index != restore and (GRADLE_HOME_WRITE.search(step.run) or GRADLE_RUN.search(step.run)):
            violations.append(f'{job_name}: step {index} ({step.fields.get("name")}) runs Gradle or writes '
                              f'~/.gradle before the seed is copied')
    seeded = [command for command in _commands(steps[build].run) if SEED_CONTEXT in command]
    if len(seeded) != 1 or not seeded[0].endswith(' backend'):
        violations.append(f'{job_name}: the seed goes to another build than backend/')
    return violations


def release_isolation_violations(workflow):
    """The release job builds the shipped image from an empty Gradle home: no cache, no seed."""
    violations = []
    steps = workflow.jobs['release'].steps
    for step in steps:
        where = f'release: {step.fields.get("name") or step.uses}'
        if GRADLE_PATH in step.maps['with'].get('path', '') or 'gradle-seed' in step.run + ' '.join(
                _all_with_values(step)):
            violations.append(f'{where}: the release job takes a Gradle cache or a seed')
    builds = [command for step in steps for command in _commands(step.run) if command.endswith(' backend')]
    if len(builds) != 1 or not builds[0].startswith(RELEASE_BUILD) or '--build-context' in builds[0]:
        violations.append(f'release: the backend image is not built by {RELEASE_BUILD} without a build context')
    return violations


# What would let a release job ship or reuse an image that Verify built (seeded) instead of its own:
# the run's artifacts, image archives, Verify's image tags or Verify's job outputs.
VERIFY_IMAGE_REUSE = (
    re.compile(r'e2e-images'),
    re.compile(r'ci-images\.py'),
    re.compile(r'docker\s+(?:image\s+)?(?:load|import)\b'),
    re.compile(r'needs\.[A-Za-z0-9_-]+\.outputs'),
    re.compile(r'actions/download-artifact@'),
    re.compile(r'gh\s+run\s+download\b'),
    re.compile(r'hookrelay-[a-z-]+:(?:local|ci)\b'),
    re.compile(r'actions/artifacts'),
    re.compile(r'\bskopeo\b'),
    re.compile(r'docker-archive:'),
)


def release_reuse_violations(workflow):
    """No job of release.yml but the call of verify.yml touches what Verify built."""
    violations = []
    for job in workflow.jobs.values():
        if job.fields.get('uses') == './.github/workflows/verify.yml':
            continue
        text = '\n'.join(line for line in job.lines if not line.lstrip().startswith('#'))
        for pattern in VERIFY_IMAGE_REUSE:
            for match in pattern.finditer(text):
                violations.append(f'{job.name}: {match.group(0)} reuses what Verify built')
    return violations


def backend_builds(workflows):
    """(file/job, command) of every docker build of the backend/ context."""
    builds = []
    for file_name, workflow in workflows.items():
        for job in workflow.jobs.values():
            for step in job.steps:
                for command in _commands(step.run):
                    image_build = 'docker build' in command or 'docker-build-ci.sh' in command or command.startswith('build ')
                    if image_build and command.endswith(' backend'):
                        builds.append((f'{file_name}/{job.name}', command))
    return builds


def logical_instructions(text):
    """Dockerfile instructions: comment lines dropped, continuation lines joined."""
    instructions, current = [], ''
    for line in text.splitlines():
        if line.lstrip().startswith('#') or (not line.strip() and not current):
            continue
        if line.rstrip().endswith('\\'):
            current += line.rstrip()[:-1] + ' '
            continue
        instructions.append(re.sub(r'\s+', ' ', current + line).strip())
        current = ''
    return instructions


def dockerfile_seed_violations(text):
    """backend/Dockerfile: an empty default seed, only modules-2 taken from it, the jar built from source."""
    instructions = logical_instructions(text)
    violations = []
    froms = [index for index, line in enumerate(instructions) if line.upper().startswith('FROM ')]
    if not froms or instructions[froms[0]] != 'FROM scratch AS gradle-seed':
        violations.append('the first stage is not the empty FROM scratch AS gradle-seed')
    mentions = [line for line in instructions if 'gradle-seed' in line]
    mounts = [line for line in mentions if line.startswith('RUN ')]
    if len(mentions) != 2 or len(mounts) != 1:
        violations.append('gradle-seed is used elsewhere than its stage and one RUN mount')
        return violations
    (mount,) = mounts
    if not mount.startswith('RUN --mount=type=bind,from=gradle-seed,target=/tmp/gradle-seed '):
        violations.append('the seed is not a read-only bind mount at /tmp/gradle-seed')
    if set(re.findall(r'/tmp/gradle-seed\S*', mount)) != {
            '/tmp/gradle-seed', '/tmp/gradle-seed/modules-2', '/tmp/gradle-seed/modules-2/.'}:
        violations.append('more than the seed\'s modules-2 is read')
    if 'cp -R /tmp/gradle-seed/modules-2/. "$HOME/.gradle/caches/modules-2/";' not in mount:
        violations.append('the seed is not copied into the module cache only')
    if ('odd=$(find /tmp/gradle-seed/modules-2 ! -type f ! -type d -print -quit);' not in mount
            or 'refusing the seed" >&2; exit 1;' not in mount
            or mount.index('-print -quit') > mount.index('cp -R ')):
        violations.append('a seed holding symlinks or other non-regular files is not refused before the copy')
    if "\\( -name '*.lock' -o -name gc.properties \\) -type f -delete" not in mount:
        violations.append('the seed\'s lock files are not removed')
    if not mount.endswith('./gradlew --no-daemon dependencies'):
        violations.append('the seeded RUN does not end with the dependency resolution')
    copies_from = [line for line in instructions if line.startswith('COPY --from')]
    if copies_from != ['COPY --from=build /workspace/build/libs/hookrelay-api-${APP_VERSION}.jar app.jar']:
        violations.append('the runtime stage copies something other than the jar the build stage built')
    sources = instructions.index('COPY --chown=gradle:gradle src ./src') if (
        'COPY --chown=gradle:gradle src ./src' in instructions) else -1
    boot_jars = [index for index, line in enumerate(instructions)
                 if line.startswith('RUN ./gradlew --no-daemon bootJar')]
    if sources < 0 or len(boot_jars) != 1 or not sources < boot_jars[0] < froms[-1]:
        violations.append('the jar is not built from the copied sources in the build stage')
    return violations


def verification_violations(texts):
    """Gradle verification, locking and the verification metadata of the image build stay strict."""
    violations = []
    for name, text in texts.items():
        if name.endswith('.yml') or name in GUARDED_FILES:
            for pattern in WEAKENING:
                for match in pattern.finditer(text):
                    violations.append(f'{name}: {match.group(0).strip()}')
    metadata = texts['backend/gradle/verification-metadata.xml']
    if '<verify-metadata>true</verify-metadata>' not in metadata:
        violations.append('verification-metadata.xml: metadata files are not verified')
    # No trust rule exists today (none is reviewed): each one exempts artifacts from the checksum
    # check (trusted-artifacts/trust), accepts a second checksum (also-trust) or lets a key stand in
    # for checksums (trusted-key).
    for match in TRUST_RULE.finditer(metadata):
        violations.append(f'verification-metadata.xml: <{match.group(1)}> trust rule')
    if 'lockAllConfigurations()' not in texts['backend/build.gradle.kts']:
        violations.append('build.gradle.kts: not every configuration is locked')
    instructions = logical_instructions(texts['backend/Dockerfile'])
    gradle_runs = [index for index, line in enumerate(instructions) if line.startswith('RUN ') and './gradlew' in line]
    inputs = ('COPY --chown=gradle:gradle gradle ./gradle',
              'COPY --chown=gradle:gradle settings.gradle.kts build.gradle.kts gradle.properties gradle.lockfile '
              'settings-gradle.lockfile buildscript-gradle.lockfile ./')
    for line in inputs:
        if line not in instructions or not gradle_runs or instructions.index(line) > gradle_runs[0]:
            violations.append(f'Dockerfile: "{line}" does not come before the first Gradle run')
    ignored = {line.strip().rstrip('/') for line in texts['backend/.dockerignore'].splitlines()}
    for entry in ('gradle', 'gradle/verification-metadata.xml', '*.xml', '*.lockfile', 'gradle/*'):
        if entry in ignored:
            violations.append(f'.dockerignore: {entry} keeps verification or lock state out of the image build')
    return violations


def guarded_texts():
    texts = {path.name: path.read_text(encoding='utf-8') for path in sorted(WORKFLOWS.glob('*.yml'))}
    for relative in (*GUARDED_FILES, 'backend/gradle/verification-metadata.xml', 'backend/.dockerignore'):
        texts[relative] = (ROOT / relative).read_text(encoding='utf-8')
    return texts


def mutate_job(text, job, old, new):
    """``text`` with ``old`` replaced by ``new`` once, inside the block of ``job`` only."""
    match = re.search(rf'^  {re.escape(job)}:\n(?:(?!  [A-Za-z0-9_-]+:\n).*\n|\n)*', text, re.MULTILINE)
    block = match.group(0)
    if block.count(old) != 1:
        raise AssertionError(f'{job}: {old!r} occurs {block.count(old)} times')
    return text[:match.start()] + block.replace(old, new) + text[match.end():]


SEED_STEP = f'        run: {SEED_RUN}\n'
SAVE_STEP = ('      - name: Save the Gradle cache\n'
             '        uses: actions/cache/save@55cc8345863c7cc4c66a329aec7e433d2d1c52a9 # v6.1.0\n'
             '        with:\n'
             f'          path: {GRADLE_PATH}\n'
             '          key: gradle-dependencies-${{ runner.os }}-${{ github.run_id }}\n')


class GradleSeedWorkflowTest(unittest.TestCase):

    # ==================== COMMITTED WIRING ====================

    def test_givenEveryWorkflow_whenGradleCacheSavesAndRestoresRead_thenOnlyTheWarmUpSavesItsRestoredKey(self):
        # When
        violations = gradle_cache_violations(all_workflows())

        # Then
        self.assertEqual([], violations)
        warm_up = load('verify.yml').jobs['gradle-dependencies'].steps
        saves = [step for step in warm_up if step.uses.startswith('actions/cache/save@')]
        self.assertEqual(["steps.gradle-cache.outputs.cache-hit != 'true'"], [step.condition for step in saves])
        # An exact hit skips the resolve only because the save follows a successful resolve under the
        # same condition: neither may run regardless of the outcome before it.
        resolves = [index for index, step in enumerate(warm_up) if 'gradle-resolve resolveDependencies' in step.run]
        self.assertEqual(1, len(resolves))
        self.assertEqual("steps.gradle-cache.outputs.cache-hit != 'true'", warm_up[resolves[0]].condition)
        self.assertLess(resolves[0], warm_up.index(saves[0]))
        for step in (warm_up[resolves[0]], saves[0]):
            self.assertNotIn('continue-on-error', step.fields)
            self.assertNotIn('always()', step.condition)

    def test_givenBackendImageBuilds_whenRead_thenEachIsSeededWithACopyOfTheRestoredCacheOnly(self):
        for file_name, job in SEEDED_BUILDS:
            with self.subTest(f'{file_name}/{job}'):
                # When
                violations = seed_violations(load(file_name), job)

                # Then
                self.assertEqual([], violations)

    def test_givenEveryWorkflow_whenDockerBuildsOfBackendRead_thenOnlyTheListedOnesAreUnseeded(self):
        # When: every docker build of the backend/ context, in every workflow. The nightly restore
        # drill keeps building without the seed, so CI still proves the standalone build.
        builds = backend_builds(all_workflows())

        # Then
        self.assertEqual(['verify.yml/images'], [where for where, command in builds if SEED_CONTEXT in command])
        self.assertEqual(UNSEEDED_BUILDS, sorted(where for where, command in builds if '--build-context' not in command))

    def test_givenImagesJob_whenRead_thenNoGradleRunsOnItsRunnerBesideTheImageBuilds(self):
        # When: the application SBOM ran here beside the five builds and competed with the backend
        # image build for the runner's CPUs; it is the sbom job's now
        steps = load('verify.yml').jobs['images'].steps

        # Then
        self.assertEqual([], [step.fields.get('name') for step in steps if GRADLE_RUN.search(step.run)])
        self.assertEqual([], [step.uses for step in steps if step.uses.startswith('actions/setup-java@')])

    def test_givenSbomJob_whenRead_thenItWritesPackageReportsThatImageScansRestores(self):
        # Given
        verify = load('verify.yml')
        sbom, scans = verify.jobs['sbom'], verify.jobs['image-scans']

        # When
        uploads = [step.maps['with'] for step in sbom.steps if step.uses.startswith('actions/upload-artifact@')]
        restores = [step for step in scans.steps if step.maps['with'].get('name') == 'package-reports']

        # Then: the SBOM of a restored module cache, uploaded also after a failure, restored when it exists
        self.assertIn('scripts/gradle-ci.sh gradle-sbom clean cyclonedxBom', '\n'.join(step.run for step in sbom.steps))
        self.assertEqual([{'name': 'package-reports', 'path': 'backend/build/reports/', 'retention-days': '14'}], uploads)
        self.assertEqual(['always()'], [step.condition for step in sbom.steps if step.uses.startswith('actions/upload-artifact@')])
        self.assertEqual(['changes', 'images', 'sbom'], scans.needs)
        self.assertEqual(["needs.sbom.result == 'success'"], [step.condition for step in restores])
        self.assertIn('sbom', verify.jobs['build'].needs)

    def test_givenRelease_whenRead_thenTheShippedImageIsBuiltFromAnEmptyGradleHome(self):
        # When
        violations = release_isolation_violations(load('release.yml'))

        # Then
        self.assertEqual([], violations)

    # ==================== MUTATIONS THE CHECKS MUST CATCH ====================

    def test_givenSeedFromAnotherSource_whenChecked_thenViolationReported(self):
        verify = load('verify.yml').text
        artifact = ('        uses: actions/download-artifact@37930b1c2abaa49bbe596cd826c3c89aef350131 # v7.0.0\n'
                    '        with:\n'
                    '          name: gradle-seed\n'
                    '          path: ${{ runner.temp }}/gradle-seed\n')
        mutations = {
            # A seed handed over as an artifact, which any pull request run can upload.
            'seed downloaded as an artifact': mutate_job(verify, 'images', SEED_STEP, artifact),
            # Something writes into the seed after the copy.
            'seed refilled after the copy': mutate_job(
                verify, 'images', SEED_STEP,
                SEED_STEP + '      - name: Refill\n'
                            '        run: cp -R pr-cache/. "$RUNNER_TEMP/gradle-seed/modules-2/"\n'),
            # The restored cache is overwritten before it is copied.
            'Gradle home written before the copy': mutate_job(
                verify, 'images', '      - name: Copy the restored module cache',
                '      - name: Overwrite\n'
                '        run: cp -R pr-cache ~/.gradle/caches/modules-2\n'
                '      - name: Copy the restored module cache'),
            # A Gradle run on the runner before the copy can change the cache.
            'Gradle run before the copy': mutate_job(
                verify, 'images', '      - name: Copy the restored module cache',
                '      - name: SBOM first\n'
                '        run: scripts/gradle-ci.sh gradle-sbom cyclonedxBom\n'
                '      - name: Copy the restored module cache'),
            # A key that a pull request's own job writes.
            'restore of a pull-request key': mutate_job(
                verify, 'images', f'          key: {GRADLE_KEY}\n',
                '          key: gradle-seed-${{ github.head_ref }}\n'),
        }
        for label, text in mutations.items():
            with self.subTest(label):
                # When
                workflow = Workflow(WORKFLOWS / 'verify.yml', text)
                violations = seed_violations(workflow, 'images') + gradle_cache_violations({'verify.yml': workflow})

                # Then
                self.assertNotEqual([], violations)

    def test_givenGradleCacheSavedOutsideTheWarmUp_whenChecked_thenViolationReported(self):
        for file_name, job, anchor in (
                ('verify.yml', 'images', '      - name: Copy the restored module cache'),
                ('release.yml', 'release', '      - name: Build the release image from source')):
            with self.subTest(f'{file_name}/{job}'):
                # Given: a save that a pull request run (images) or a tag run (release) would make
                text = mutate_job(load(file_name).text, job, anchor, SAVE_STEP + anchor)

                # When
                violations = gradle_cache_violations({file_name: Workflow(WORKFLOWS / file_name, text)})

                # Then
                self.assertEqual(1, len(violations), violations)
                self.assertIn('only the warm-up job saves the Gradle cache', violations[0])

    def test_givenReleaseTakingACacheOrSeed_whenChecked_thenViolationReported(self):
        release = load('release.yml').text
        anchor = '      - name: Build the release image from source with strict dependency verification\n'
        restore = ('      - name: Restore the Gradle dependency cache\n'
                   '        uses: actions/cache/restore@55cc8345863c7cc4c66a329aec7e433d2d1c52a9 # v6.1.0\n'
                   '        with:\n'
                   f'          path: {GRADLE_PATH}\n'
                   f'          key: {GRADLE_KEY}\n')
        mutations = {
            'Gradle cache restored': mutate_job(release, 'release', anchor, restore + anchor),
            'seeded release build': mutate_job(release, 'release', '-t "$IMAGE:$TAG" backend',
                                               f'{SEED_CONTEXT} -t "$IMAGE:$TAG" backend'),
            'plain docker build without the retry script': mutate_job(
                release, 'release', 'scripts/docker-build-ci.sh release-image-build',
                'docker build --progress=plain'),
        }
        for label, text in mutations.items():
            with self.subTest(label):
                # When
                violations = release_isolation_violations(Workflow(WORKFLOWS / 'release.yml', text))

                # Then
                self.assertNotEqual([], violations)

    def test_givenRelease_whenRead_thenNoJobReusesWhatVerifyBuilt(self):
        # When
        violations = release_reuse_violations(load('release.yml'))

        # Then
        self.assertEqual([], violations)

    def test_givenReleaseReusingVerifysImages_whenChecked_thenViolationReported(self):
        release = load('release.yml').text
        anchor = '      - name: Restore Trivy databases'
        steps = {
            'e2e-images downloaded': ('      - uses: actions/download-artifact@37930b1c2abaa49bbe596cd826c3c89aef350131 # v7.0.0\n'
                                      '        with:\n'
                                      '          name: e2e-images\n'
                                      '          path: images\n'),
            'any artifact downloaded': ('      - uses: actions/download-artifact@37930b1c2abaa49bbe596cd826c3c89aef350131 # v7.0.0\n'
                                        '        with:\n'
                                        '          name: release-candidate\n'),
            'ci-images.py load': ('      - name: Load\n'
                                  '        run: python3 scripts/ci-images.py load --dir images --count 5 --image x\n'),
            'docker load': '      - name: Load\n        run: gunzip -c images/backend.tar.gz | docker load\n',
            'docker image import': '      - name: Import\n        run: docker image import images/backend.tar backend\n',
            "Verify's image retagged": '      - name: Retag\n        run: docker tag hookrelay-review:local "$IMAGE:$TAG"\n',
            "Verify's job outputs": ('      - name: Expect\n'
                                     '        env:\n'
                                     '          IDS: ${{ needs.verify.outputs.image_ids }}\n'
                                     '        run: echo "$IDS"\n'),
            'gh run download': '      - name: Fetch\n        run: gh run download "$GITHUB_RUN_ID" -n release-candidate\n',
            'artifact API': '      - name: Fetch\n        run: gh api "repos/$GITHUB_REPOSITORY/actions/artifacts/1/zip" > images.zip\n',
            'skopeo copy': '      - name: Push\n        run: skopeo copy docker-archive:images/backend.tar "docker://$IMAGE:$TAG"\n',
        }
        for label, step in steps.items():
            with self.subTest(label):
                # Given: the reviewer's attack, a release that ships Verify's seeded image
                text = mutate_job(release, 'release', anchor, step + anchor)

                # When
                violations = release_reuse_violations(Workflow(WORKFLOWS / 'release.yml', text))

                # Then
                self.assertNotEqual([], violations)

    def test_givenAnotherReleaseJobLoadingVerifysImages_whenChecked_thenViolationReported(self):
        # Given: a second job of release.yml that publishes Verify's image
        release = load('release.yml').text
        job = ('  publish:\n'
               '    needs: verify\n'
               '    runs-on: ubuntu-24.04\n'
               '    steps:\n'
               '      - name: Load and push\n'
               '        run: docker load -i backend.tar && docker push "$IMAGE"\n')
        text = release.replace('\n  release:\n', '\n' + job + '  release:\n', 1)

        # When
        violations = release_reuse_violations(Workflow(WORKFLOWS / 'release.yml', text))

        # Then
        self.assertEqual(['publish: docker load reuses what Verify built'], violations)

    def test_givenUnseededBackendBuild_whenChecked_thenViolationReported(self):
        # Given: the seed copied, but handed to the dashboard build instead
        verify = load('verify.yml').text
        text = mutate_job(verify, 'images', f' {SEED_CONTEXT} \\\n            -t hookrelay-review:local backend',
                          ' -t hookrelay-review:local backend')
        text = mutate_job(text, 'images', '-t hookrelay-frontend:local frontend',
                          f'{SEED_CONTEXT} -t hookrelay-frontend:local frontend')

        # When
        violations = seed_violations(Workflow(WORKFLOWS / 'verify.yml', text), 'images')

        # Then
        self.assertIn('images: the seed goes to another build than backend/', violations)


class GradleSeedDockerfileTest(unittest.TestCase):

    def setUp(self):
        self.dockerfile = (BACKEND / 'Dockerfile').read_text(encoding='utf-8')

    # ==================== COMMITTED DOCKERFILE ====================

    def test_givenBackendDockerfile_whenRead_thenSeedIsEmptyByDefaultAndOnlyItsModulesAreCopied(self):
        # When
        violations = dockerfile_seed_violations(self.dockerfile)

        # Then
        self.assertEqual([], violations)

    # ==================== MUTATIONS THE CHECK MUST CATCH ====================

    def test_givenSeedUsedBeyondTheModuleCache_whenChecked_thenViolationReported(self):
        mount = 'RUN --mount=type=bind,from=gradle-seed,target=/tmp/gradle-seed'
        copy = 'cp -R /tmp/gradle-seed/modules-2/. "$HOME/.gradle/caches/modules-2/";'
        mutations = {
            'whole Gradle home from the seed (build cache, transforms)':
                (copy, 'cp -R /tmp/gradle-seed/. "$HOME/.gradle/";'),
            'writable mount': (mount, mount + ',rw'),
            'lock files kept': ("-name '*.lock' -o -name gc.properties", "-name '*.tmp' -o -name gc.properties"),
            'symlinks in the seed accepted': ('exit 1; fi;', 'fi;'),
            'seed copied into the workspace with COPY':
                ('COPY --chown=gradle:gradle src ./src',
                 'COPY --from=gradle-seed / /workspace/build/\nCOPY --chown=gradle:gradle src ./src'),
            'jar taken from the seed':
                ('COPY --from=build /workspace/build/libs/hookrelay-api-${APP_VERSION}.jar app.jar',
                 'COPY --from=gradle-seed /hookrelay-api.jar app.jar'),
            'jar no longer built': ('RUN ./gradlew --no-daemon bootJar', 'RUN ./gradlew --no-daemon classes'),
            'seed stage from an image': ('FROM scratch AS gradle-seed', 'FROM busybox AS gradle-seed'),
        }
        for label, (old, new) in mutations.items():
            with self.subTest(label):
                # Given
                self.assertEqual(1, self.dockerfile.count(old), old)
                mutated = self.dockerfile.replace(old, new)

                # When
                violations = dockerfile_seed_violations(mutated)

                # Then
                self.assertNotEqual([], violations)


class DependencyVerificationTest(unittest.TestCase):

    # ==================== COMMITTED STATE ====================

    def test_givenImageAndCiBuilds_whenRead_thenVerificationAndLockingStayStrict(self):
        # When
        violations = verification_violations(guarded_texts())

        # Then
        self.assertEqual([], violations)

    # ==================== MUTATIONS THE CHECK MUST CATCH ====================

    def test_givenVerificationWeakened_whenChecked_thenViolationReported(self):
        gradle_run = './gradlew --no-daemon dependencies'
        mutations = {
            'verification off on the seeded run':
                ('backend/Dockerfile', gradle_run, './gradlew --no-daemon --dependency-verification=off dependencies'),
            'lenient verification on the jar build':
                ('backend/Dockerfile', 'RUN ./gradlew --no-daemon bootJar', 'RUN ./gradlew --no-daemon -F lenient bootJar'),
            'verification off by system property':
                ('backend/Dockerfile', gradle_run, './gradlew -Dorg.gradle.dependency.verification=off dependencies'),
            'offline resolution hiding a miss': ('backend/Dockerfile', gradle_run, './gradlew --no-daemon --offline dependencies'),
            'verification off in gradle.properties':
                ('backend/gradle.properties', 'org.gradle.caching=true',
                 'org.gradle.caching=true\norg.gradle.dependency.verification=off'),
            'every artifact trusted (the review finding)':
                ('backend/gradle/verification-metadata.xml', '   </configuration>',
                 '      <trusted-artifacts>\n         <trust file=".*" regex="true"/>\n      </trusted-artifacts>\n'
                 '   </configuration>'),
            'a group trusted':
                ('backend/gradle/verification-metadata.xml', '   </configuration>',
                 '      <trusted-artifacts>\n         <trust group="org.springframework"/>\n      </trusted-artifacts>\n'
                 '   </configuration>'),
            'a second checksum accepted':
                ('backend/gradle/verification-metadata.xml',
                 '<sha256 value="0addec670fedcd3f113c5c8091d783280d23f75e3acb841b61a9cdb079376a08" origin="Generated by Gradle"/>',
                 '<sha256 value="0addec670fedcd3f113c5c8091d783280d23f75e3acb841b61a9cdb079376a08" origin="Generated by Gradle">'
                 '<also-trust value="00"/></sha256>'),
            'a key trusted for a group':
                ('backend/gradle/verification-metadata.xml', '   </configuration>',
                 '      <trusted-keys>\n         <trusted-key id="0123456789ABCDEF" group="org.springframework"/>\n'
                 '      </trusted-keys>\n   </configuration>'),
            'metadata files not verified':
                ('backend/gradle/verification-metadata.xml', '<verify-metadata>true</verify-metadata>',
                 '<verify-metadata>false</verify-metadata>'),
            'metadata regenerated in CI':
                ('verify.yml', 'scripts/gradle-ci.sh gradle-resolve resolveDependencies',
                 'scripts/gradle-ci.sh gradle-resolve resolveDependencies --write-verification-metadata sha256'),
            'locks rewritten in CI':
                ('verify.yml', 'scripts/gradle-ci.sh gradle-resolve resolveDependencies',
                 'scripts/gradle-ci.sh gradle-resolve resolveDependencies --write-locks'),
            'locking dropped': ('backend/build.gradle.kts', 'lockAllConfigurations()', 'lockMode.set(LockMode.LENIENT)'),
            'modules taken out of the lock state':
                ('backend/build.gradle.kts', 'lockAllConfigurations()',
                 'lockAllConfigurations()\n    ignoredDependencies.add("org.springframework:*")'),
            'metadata kept out of the build context':
                ('backend/.dockerignore', '.gradle/', '.gradle/\ngradle/verification-metadata.xml'),
            'verification metadata copied after resolution':
                ('backend/Dockerfile', 'COPY --chown=gradle:gradle gradle ./gradle\n', ''),
        }
        texts = guarded_texts()
        for label, (name, old, new) in mutations.items():
            with self.subTest(label):
                # Given
                self.assertEqual(1, texts[name].count(old), f'{name}: {old}')
                mutated = dict(texts, **{name: texts[name].replace(old, new)})

                # When
                violations = verification_violations(mutated)

                # Then
                self.assertNotEqual([], violations)


if __name__ == '__main__':
    unittest.main()
