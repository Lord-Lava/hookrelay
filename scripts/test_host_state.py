"""Unit tests for deploy/bin/host-state.py and the units of deploy/systemd (remediation step R8.4b).

host-state.py runs in-process against a temporary state directory, stamp directory and checkout
whose scripts/backup/ holds fake job scripts that record how they were started; the clock and the
boot identity are injected. `systemctl start hookrelay-job@<job>.service`, which run-overdue uses,
is replaced by a fake systemd that records the unit and runs it as hookrelay-job@.service does (its
ExecStartPre, then its ExecStart, in-process); the real starter is tested with a fake `systemctl` on
PATH. The systemd units are parsed statically and compared with the job table. No Docker, no
systemd, no root."""
import fcntl
import importlib.util
import io
import os
import re
import shlex
import subprocess
import tempfile
import unittest
from contextlib import redirect_stdout
from unittest import mock
from datetime import datetime, timezone
from pathlib import Path

REPOSITORY = Path(__file__).resolve().parent.parent
SCRIPT = REPOSITORY / 'deploy' / 'bin' / 'host-state.py'
UNITS = REPOSITORY / 'deploy' / 'systemd'


def load_tool():
    spec = importlib.util.spec_from_file_location('host_state', SCRIPT)
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


tool = load_tool()

FAKE_JOB = '''#!/bin/sh
printf '%s|%s|%s|%s\\n' "$(basename "$0")" "$*" "${HOOKRELAY_SECRETS_DIR:-}" "${HOOKRELAY_BACKUP_AZURE_ACCOUNT:-}" >> "$(dirname "$0")/calls.log"
env | cut -d= -f1 | sort | tr '\\n' ' ' >> "$(dirname "$0")/environment.log"
printf '%s\\n' "${HOOKRELAY_JOB_DEADLINE:-}" >> "$(dirname "$0")/deadline.log"
if [ -f "$(dirname "$0")/$(basename "$0").hang" ]; then
  sleep 60 &
  echo $! > "$(dirname "$0")/child.pid"
  wait
fi
echo >> "$(dirname "$0")/environment.log"
status_file="$(dirname "$0")/$(basename "$0").status"
[ -f "$status_file" ] && exit "$(cat "$status_file")"
exit 0
'''
RECIPIENT = 'age1' + 'q' * 58


def utc(text):
    return datetime.strptime(text, '%Y-%m-%dT%H:%M').replace(tzinfo=timezone.utc).timestamp()


def parse_unit(text):
    """{section: [(key, value)]} of a systemd unit file (comments and blank lines skipped)."""
    sections, current = {}, None
    for line in text.splitlines():
        line = line.strip()
        if not line or line.startswith(('#', ';')):
            continue
        if line.startswith('[') and line.endswith(']'):
            current = sections.setdefault(line[1:-1], [])
        else:
            key, value = line.split('=', 1)
            current.append((key.strip(), value.strip()))
    return sections


def values(unit, section, key):
    return [value for name, value in unit.get(section, []) if name == key]


def timespan(text):
    """Seconds of a systemd time span such as 19h, 90min or 1h 30min."""
    units = {'h': 3600, 'min': 60, 's': 1}
    parts = re.findall(r'(\d+)\s*(h|min|s)', text)
    if not parts or re.sub(r'(\d+)\s*(h|min|s)|\s', '', text):
        raise ValueError(f'not a time span this test reads: {text}')
    return sum(int(number) * units[unit] for number, unit in parts)


JOB_UNIT = parse_unit((UNITS / 'hookrelay-job@.service').read_text())


class Clock:

    def __init__(self, text):
        self.stamp = utc(text)

    def __call__(self):
        return self.stamp

    def set(self, text):
        self.stamp = utc(text)


class HostFixture(unittest.TestCase):

    def setUp(self):
        self.temporary = tempfile.TemporaryDirectory()
        root = Path(self.temporary.name).resolve()
        self.checkout = root / 'checkout'
        self.backup = self.checkout / 'scripts' / 'backup'
        self.backup.mkdir(parents=True)
        for name in ('pgbackrest.sh', 'pg-dump.sh', 'rabbitmq-export-definitions.sh'):
            (self.backup / name).write_text(FAKE_JOB)
            (self.backup / name).chmod(0o755)
        (self.checkout / 'deploy').mkdir()
        self.secrets = root / 'run' / 'secrets'
        self.secrets.mkdir(parents=True)
        self.write_env(recipient=RECIPIENT)
        self.state_dir = root / 'run' / 'state'
        self.stamp_dir = root / 'var' / 'jobs'
        self.boot_id = 'boot-1'
        self.clock = Clock('2026-12-08T08:00')  # a Tuesday
        self.elapsed = [0.0]
        self.sleeps = []
        self.host = tool.Host(self.state_dir, self.stamp_dir, self.checkout, now=self.clock,
                              boot_id=lambda: self.boot_id, boot_time=lambda: int(utc('2026-12-08T07:58')),
                              monotonic=lambda: self.elapsed[0], sleep=self.fake_sleep)
        self.on_sleep = None
        self.units = []
        self.host.start_unit = self.fake_systemd

    def fake_sleep(self, seconds):
        """No real wait: advances the monotonic clock and runs what happens meanwhile."""
        self.sleeps.append(seconds)
        self.elapsed[0] += seconds
        if self.on_sleep:
            self.on_sleep()

    def fake_systemd(self, unit):
        """systemctl start <unit> of a oneshot hookrelay-job@<job>.service: ExecStartPre, then
        ExecStart, as the unit file of deploy/systemd states them; 0 when both succeed, else 1."""
        self.units.append(unit)
        job = re.fullmatch(r'hookrelay-job@([a-z-]+)\.service', unit).group(1)
        for key in ('ExecStartPre', 'ExecStart'):
            for line in values(JOB_UNIT, 'Service', key):
                arguments = [job if part == '%i' else part for part in shlex.split(line)[1:]]
                if tool.main(arguments, host=self.host) != 0:
                    return 1
        return 0

    def tearDown(self):
        self.temporary.cleanup()

    def write_env(self, recipient=''):
        (self.checkout / 'deploy' / '.env.prod').write_text(
            f'# deployment\nHOOKRELAY_SECRETS_DIR={self.secrets}\nHOOKRELAY_BACKUP_AZURE_ACCOUNT=hookrelaybeta\n'
            f'HOOKRELAY_DUMP_RECIPIENT={recipient}\nHOOKRELAY_IMAGE=ghcr.io/lord-lava/hookrelay@sha256:{"a" * 64}\n')

    def render_secrets(self):
        (self.secrets / 'spring.datasource.password').write_text('synthetic')

    def unlock(self):
        self.render_secrets()
        with redirect_stdout(io.StringIO()):
            self.assertEqual(0, self.host.mark_unlocked())

    def calls(self):
        log = self.backup / 'calls.log'
        return log.read_text().splitlines() if log.exists() else []

    def call(self, *arguments):
        output = io.StringIO()
        with redirect_stdout(output):
            status = tool.main(list(arguments), host=self.host)
        return status, output.getvalue()

    def stamp(self, job, text):
        self.stamp_dir.mkdir(parents=True, exist_ok=True)
        (self.stamp_dir / f'{job}.last-success').write_text(f'{int(utc(text))}\n')

    def metric(self, name):
        text = (self.state_dir / 'hookrelay-host.prom').read_text()
        match = re.search(rf'^{re.escape(name)} (\S+)$', text, re.MULTILINE)
        return float(match.group(1)) if match else None


class ScheduleTest(unittest.TestCase):

    # ==================== SCHEDULE ====================

    def test_givenEachJob_whenRendered_thenOnCalendarIsTheDocumentedSchedule(self):
        # Given the schedule of docs/operations/backup-restore.md
        expected = {'backup-full': 'Sun *-*-* 01:30:00 UTC', 'backup-diff': 'Mon..Sat *-*-* 01:30:00 UTC',
                    'logical-dump': '*-*-* 02:15:00 UTC', 'rabbitmq-export': '*-*-* 02:45:00 UTC',
                    'backup-verify': 'Sun *-*-* 03:30:00 UTC'}

        # When
        rendered = {job.name: tool.on_calendar(job) for job in tool.JOBS}

        # Then
        self.assertEqual(expected, rendered)

    def test_givenTimes_whenPreviousRunComputed_thenTheLastScheduledTimeAtOrBeforeIt(self):
        cases = (('backup-diff', '2026-12-08T08:00', '2026-12-08T01:30'),   # Tuesday after the run
                 ('backup-diff', '2026-12-08T01:29', '2026-12-07T01:30'),   # Tuesday before the run
                 ('backup-diff', '2026-12-07T00:10', '2026-12-05T01:30'),   # Monday night: Saturday's
                 ('backup-full', '2026-12-08T08:00', '2026-12-06T01:30'),   # the last Sunday
                 ('backup-full', '2026-12-06T01:30', '2026-12-06T01:30'),   # exactly at the run
                 ('backup-verify', '2026-12-06T03:00', '2026-11-29T03:30'),
                 ('logical-dump', '2026-12-08T02:00', '2026-12-07T02:15'))
        for name, now, expected in cases:
            with self.subTest(job=name, now=now):
                # Given
                job = tool.job_named(name)

                # When
                previous = tool.previous_run(job, datetime.fromtimestamp(utc(now), tz=timezone.utc))

                # Then
                self.assertEqual(utc(expected), previous.timestamp())


class SystemdUnitsTest(unittest.TestCase):

    # ==================== SYSTEMD UNITS ====================

    def test_givenTimers_whenParsed_thenOneTimerPerJobWithItsScheduleAndPersistent(self):
        # Given
        timers = {path.name: parse_unit(path.read_text()) for path in sorted(UNITS.glob('*.timer'))
                  if path.name != 'hookrelay-storage-check.timer'}

        # When
        names = set(timers)

        # Then
        self.assertEqual({f'hookrelay-{name}.timer' for name in tool.JOB_NAMES}, names)
        for job in tool.JOBS:
            with self.subTest(job=job.name):
                timer = timers[f'hookrelay-{job.name}.timer']
                self.assertEqual([tool.on_calendar(job)], values(timer, 'Timer', 'OnCalendar'))
                self.assertEqual(['true'], values(timer, 'Timer', 'Persistent'))
                self.assertEqual([f'hookrelay-job@{job.name}.service'], values(timer, 'Timer', 'Unit'))
                self.assertEqual(['timers.target'], values(timer, 'Install', 'WantedBy'))

    def test_givenJobService_whenParsed_thenTheLockedStatePreconditionRunsFirst(self):
        # Given the one service every timer starts
        unit = parse_unit((UNITS / 'hookrelay-job@.service').read_text())

        # When
        pre = values(unit, 'Service', 'ExecStartPre')
        start = values(unit, 'Service', 'ExecStart')

        # Then
        self.assertEqual(['/opt/hookrelay/deploy/bin/host-state.py require-unlocked %i'], pre)
        self.assertEqual(['/opt/hookrelay/deploy/bin/host-state.py run --if-overdue %i'], start)
        self.assertEqual(['oneshot'], values(unit, 'Service', 'Type'))
        self.assertEqual([], values(unit, 'Service', 'Restart'))
        self.assertTrue(values(unit, 'Service', 'TimeoutStartSec'))

    def test_givenJobService_whenParsed_thenItsStartDeadlineCoversTheLongestLockWaitPlusEveryJobsBudget(self):
        # Given (PR #51 review, comments 2 and 5): TimeoutStartSec counts ExecStartPre and the whole
        # ExecStart, the wait for jobs.lock included
        unit = parse_unit((UNITS / 'hookrelay-job@.service').read_text())

        # When
        deadline = [timespan(value) for value in values(unit, 'Service', 'TimeoutStartSec')]

        # Then the unit never stops a job that waited at most its bound and runs within its budget
        needed = max(tool.lock_wait_bound(job) + job.timeout + tool.JOB_STOP_GRACE + tool.JOB_KILL_GRACE
                     for job in tool.JOBS)
        self.assertEqual(1, len(deadline))
        self.assertGreaterEqual(deadline[0], needed + 10 * 60)

    def test_givenEachJob_whenItsLockWaitIsBounded_thenTheBoundAdmitsEveryOtherJobOnceAtItsFullBudget(self):
        for job in tool.JOBS:
            with self.subTest(job=job.name):
                # Given
                others = sum(other.timeout + tool.JOB_STOP_GRACE + tool.JOB_KILL_GRACE
                             for other in tool.JOBS if other.name != job.name)

                # When
                bound = tool.lock_wait_bound(job)

                # Then
                self.assertGreater(bound, others)

    def test_givenBootUnit_whenParsed_thenItWritesTheLockedStateAtEveryBoot(self):
        # Given
        unit = parse_unit((UNITS / 'hookrelay-host-state.service').read_text())

        # When
        start = values(unit, 'Service', 'ExecStart')

        # Then
        self.assertEqual(['/opt/hookrelay/deploy/bin/host-state.py boot'], start)
        self.assertEqual(['oneshot'], values(unit, 'Service', 'Type'))
        self.assertEqual(['multi-user.target'], values(unit, 'Install', 'WantedBy'))
        self.assertEqual(['docker.service'], values(unit, 'Unit', 'Before'))

    def test_givenUnitDirectory_whenListed_thenOnlyTheUnitsOfThisStep(self):
        # Given
        # When
        files = {path.name for path in UNITS.iterdir()}

        # Then
        self.assertEqual({'hookrelay-host-state.service', 'hookrelay-job@.service',
                          'hookrelay-storage-check.service', 'hookrelay-storage-check.timer'}
                         | {f'hookrelay-{name}.timer' for name in tool.JOB_NAMES}, files)


class LockStateTest(HostFixture):

    # ==================== LOCK STATE ====================

    def test_givenFreshBoot_whenBootRecorded_thenLockedInStateAndMetrics(self):
        # Given a host that has just booted
        # When
        status, _ = self.call('boot')

        # Then
        self.assertEqual(0, status)
        self.assertEqual(0, self.metric('hookrelay_host_unlocked'))
        self.assertEqual(utc('2026-12-08T07:58'), self.metric('hookrelay_host_boot_time_seconds'))
        self.assertEqual(0, self.metric('hookrelay_host_last_unlock_timestamp_seconds'))
        self.assertEqual(0o644, (self.state_dir / 'hookrelay-host.prom').stat().st_mode & 0o777)

    def test_givenLockedHost_whenJobRequiresUnlock_thenRefusedLoggedAndCounted(self):
        # Given a booted host whose secrets are not rendered
        self.call('boot')

        # When
        first, output = self.call('require-unlocked', 'backup-diff')
        second, _ = self.call('require-unlocked', 'backup-diff')

        # Then
        self.assertEqual((75, 75), (first, second))
        self.assertIn('refusing backup-diff: the host is locked', output)
        self.assertIn('deploy/bin/unlock.sh runs it', output)
        self.assertEqual(2, self.metric('hookrelay_host_task_refusals_total{task="backup-diff"}'))
        self.assertEqual(0, self.metric('hookrelay_host_task_refusals_total{task="logical-dump"}'))

    def test_givenSuccessfulDeployment_whenMarkedUnlocked_thenJobsAllowedAndUnlockTimeRecorded(self):
        # Given
        self.call('boot')
        self.render_secrets()

        # When
        status, output = self.call('mark-unlocked')
        allowed, _ = self.call('require-unlocked', 'backup-diff')

        # Then
        self.assertEqual((0, 0), (status, allowed))
        self.assertIn('unlocked at 2026-12-08T08:00:00Z', output)
        self.assertEqual(1, self.metric('hookrelay_host_unlocked'))
        self.assertEqual(utc('2026-12-08T08:00'), self.metric('hookrelay_host_last_unlock_timestamp_seconds'))

    def test_givenDeploymentRecordedWithoutRenderedSecrets_whenMarkedUnlocked_thenStaysLocked(self):
        # Given an empty secrets directory
        self.call('boot')

        # When
        status, output = self.call('mark-unlocked')
        allowed, _ = self.call('require-unlocked', 'backup-full')

        # Then
        self.assertEqual((1, 75), (status, allowed))
        self.assertIn('the host stays locked', output)
        self.assertEqual(0, self.metric('hookrelay_host_unlocked'))

    def test_givenUnlockedHost_whenItRebootsWithTheStateLeftOver_thenLockedAgainAndCountersReset(self):
        # Given an unlocked host with one refusal recorded before the unlock
        self.call('boot')
        self.call('require-unlocked', 'backup-diff')
        self.unlock()

        # When the boot identity changes (a reboot that kept the state directory)
        self.boot_id = 'boot-2'
        self.call('boot')
        allowed, _ = self.call('require-unlocked', 'backup-diff')

        # Then
        self.assertEqual(75, allowed)
        self.assertEqual(0, self.metric('hookrelay_host_unlocked'))
        self.assertEqual(1, self.metric('hookrelay_host_task_refusals_total{task="backup-diff"}'))

    def test_givenUnlockedHost_whenBootUnitStartedAgainInTheSameBoot_thenStaysUnlocked(self):
        # Given (systemctl enable --now on an unlocked host)
        self.call('boot')
        self.unlock()

        # When
        self.call('boot')

        # Then
        self.assertEqual(1, self.metric('hookrelay_host_unlocked'))

    def test_givenUnlockedHost_whenLockedByTheOperator_thenJobsRefusedUntilTheNextDeployment(self):
        # Given
        self.call('boot')
        self.unlock()

        # When
        status, output = self.call('lock')
        refused, _ = self.call('require-unlocked', 'logical-dump')

        # Then
        self.assertEqual((0, 75), (status, refused))
        self.assertIn('locked: the scheduled jobs refuse to run', output)
        self.assertEqual(0, self.metric('hookrelay_host_unlocked'))
        self.assertEqual(0, self.metric('hookrelay_host_last_unlock_timestamp_seconds'))

    def test_givenRestrictiveUmask_whenTheStateDirectoryIsCreated_thenItStaysReadableForTheTextfileCollector(self):
        # Given (maintainer comment 6) unlock.sh's umask 077 and no boot unit (no directory yet)
        previous = os.umask(0o077)
        self.addCleanup(os.umask, previous)

        # When
        self.render_secrets()
        status, _ = self.call('mark-unlocked')

        # Then a non-root node exporter can list and read the textfile
        self.assertEqual(0, status)
        self.assertEqual(0o755, self.state_dir.stat().st_mode & 0o777)
        self.assertEqual(0o644, (self.state_dir / 'hookrelay-host.prom').stat().st_mode & 0o777)

    def test_givenMissingStateFile_whenJobRequiresUnlock_thenRefused(self):
        # Given no boot unit ran (no state at all) although the secrets are rendered
        self.render_secrets()

        # When
        status, _ = self.call('require-unlocked', 'backup-full')

        # Then
        self.assertEqual(75, status)


class EnvironmentFileTest(HostFixture):

    # ==================== THE SELECTED ENVIRONMENT FILE (PR #51 review, comment 1) ====================

    def write_selected(self, secrets_dir, recipient):
        selected = self.checkout.parent / 'etc' / 'hookrelay.env'
        selected.parent.mkdir(exist_ok=True)
        selected.write_text(f'HOOKRELAY_SECRETS_DIR={secrets_dir}\nHOOKRELAY_BACKUP_AZURE_ACCOUNT=selectedaccount\n'
                            f'HOOKRELAY_DUMP_RECIPIENT={recipient}\n')
        selected.chmod(0o600)
        return selected

    def test_givenDeploymentWithASelectedFileAndNoDefault_whenMarkedUnlocked_thenUnlockedAndJobsUseThatFile(self):
        # Given deploy.sh ran with HOOKRELAY_ENV_FILE; deploy/.env.prod does not exist
        (self.checkout / 'deploy' / '.env.prod').unlink()
        selected = self.write_selected(self.secrets, RECIPIENT)
        self.render_secrets()
        self.call('boot')

        # When
        marked, output = self.call('--env-file', str(selected), 'mark-unlocked')
        allowed, _ = self.call('require-unlocked', 'logical-dump')
        ran, _ = self.call('run', 'logical-dump')

        # Then: the scheduled job (no selection of its own) reads the file of the deployment
        self.assertEqual((0, 0, 0), (marked, allowed, ran), output)
        self.assertEqual([f'pg-dump.sh|--recipient {RECIPIENT} --upload --out-dir /var/backups/hookrelay|'
                          f'{self.secrets}|selectedaccount'], self.calls())

    def test_givenDefaultFileWithOtherSettings_whenDeployedWithASelectedFile_thenJobsUseTheSelectedOne(self):
        # Given a default file whose recipient and secrets directory differ from the deployment's
        other_recipient = 'age1' + 'p' * 58
        selected = self.write_selected(self.secrets, other_recipient)
        self.write_env(recipient=RECIPIENT)
        self.render_secrets()
        self.call('boot')
        self.call('--env-file', str(selected), 'mark-unlocked')

        # When
        status, _ = self.call('run', 'logical-dump')

        # Then
        self.assertEqual(0, status)
        self.assertIn(f'--recipient {other_recipient} ', self.calls()[0])
        self.assertTrue(self.calls()[0].endswith('|selectedaccount'))

    def test_givenHookrelayEnvFileInTheEnvironment_whenMarkedUnlocked_thenThatFileIsRecorded(self):
        # Given (deploy.sh's caller exported HOOKRELAY_ENV_FILE)
        (self.checkout / 'deploy' / '.env.prod').unlink()
        selected = self.write_selected(self.secrets, RECIPIENT)
        self.render_secrets()
        self.call('boot')

        # When
        with mock.patch.dict(os.environ, {'HOOKRELAY_ENV_FILE': str(selected)}):
            marked, output = self.call('mark-unlocked')
        allowed, _ = self.call('require-unlocked', 'backup-diff')

        # Then
        self.assertEqual((0, 0), (marked, allowed), output)

    def test_givenNoSelection_whenMarkedUnlocked_thenTheDefaultFileIsUsedAsBefore(self):
        # Given the default workflow
        self.render_secrets()
        self.call('boot')

        # When
        marked, _ = self.call('mark-unlocked')
        ran, _ = self.call('run', 'backup-diff')

        # Then
        self.assertEqual((0, 0), (marked, ran))
        self.assertEqual([f'pgbackrest.sh|backup diff|{self.secrets}|hookrelaybeta'], self.calls())

    def test_givenRecordedFileWritableByOthers_whenAJobRuns_thenRefusedAndItsSettingsAreNotUsed(self):
        # Given the recorded file became writable by others after the unlock
        selected = self.write_selected(self.secrets, RECIPIENT)
        self.render_secrets()
        self.call('boot')
        self.call('--env-file', str(selected), 'mark-unlocked')
        selected.chmod(0o666)

        # When
        status, output = self.call('run', 'logical-dump')

        # Then
        self.assertEqual(75, status)
        self.assertIn('writable by group or others', output)
        self.assertEqual([], self.calls())

    def test_givenLockedAgain_whenTheNextBootStarts_thenTheRecordedFileIsForgotten(self):
        # Given
        selected = self.write_selected(self.secrets, RECIPIENT)
        self.render_secrets()
        self.call('boot')
        self.call('--env-file', str(selected), 'mark-unlocked')

        # When
        self.call('lock')

        # Then
        self.assertNotIn('env_file', (self.state_dir / 'state.json').read_text())


class JobRunTest(HostFixture):

    # ==================== RUNNING A JOB ====================

    def test_givenLockedHost_whenJobRun_thenRefusedAndNotStarted(self):
        # Given
        self.call('boot')

        # When
        status, output = self.call('run', 'backup-full')

        # Then
        self.assertEqual(75, status)
        self.assertIn('refusing backup-full', output)
        self.assertEqual([], self.calls())
        self.assertFalse((self.stamp_dir / 'backup-full.last-success').exists())

    def test_givenUnlockedHost_whenEachJobRun_thenItsCommandRunsAndSuccessIsStamped(self):
        expected = {'backup-full': 'pgbackrest.sh|backup full', 'backup-diff': 'pgbackrest.sh|backup diff',
                    'backup-verify': 'pgbackrest.sh|verify',
                    'logical-dump': f'pg-dump.sh|--recipient {RECIPIENT} --upload --out-dir /var/backups/hookrelay',
                    'rabbitmq-export': 'rabbitmq-export-definitions.sh|--out-dir /var/backups/hookrelay'}
        self.call('boot')
        self.unlock()
        for name, command in expected.items():
            with self.subTest(job=name):
                # Given
                before = len(self.calls())

                # When
                status, output = self.call('run', name)

                # Then
                self.assertEqual(0, status, output)
                self.assertEqual(f'{command}|{self.secrets}|hookrelaybeta', self.calls()[before])
                stamp = (self.stamp_dir / f'{name}.last-success').read_text().split()
                self.assertEqual([str(int(utc('2026-12-08T08:00'))), '2026-12-08T08:00:00Z'], stamp)
                self.assertEqual(utc('2026-12-08T08:00'),
                                 self.metric(f'hookrelay_host_task_last_success_timestamp_seconds{{task="{name}"}}'))

    def test_givenJobEnvironment_whenRun_thenOnlyPathHomeLangAndTheTwoBackupSettings(self):
        # Given an operator shell with unrelated and secret-looking variables
        self.call('boot')
        self.unlock()
        os.environ['HOOKRELAY_TEST_SECRET'] = 'synthetic-value-never-passed-on'
        self.addCleanup(os.environ.pop, 'HOOKRELAY_TEST_SECRET')

        # When
        self.call('run', 'backup-diff')

        # Then
        names = set((self.backup / 'environment.log').read_text().split())
        self.assertLessEqual(names, {'PATH', 'HOME', 'LANG', 'HOOKRELAY_SECRETS_DIR', 'HOOKRELAY_JOB_DEADLINE',
                                     'HOOKRELAY_BACKUP_AZURE_ACCOUNT', 'PWD', 'SHLVL', '_', 'OLDPWD'})

    def test_givenFailingJob_whenRun_thenFailureLoggedAndNoStamp(self):
        # Given
        self.call('boot')
        self.unlock()
        (self.backup / 'pgbackrest.sh.status').write_text('3\n')

        # When
        status, output = self.call('run', 'backup-diff')

        # Then
        self.assertEqual(1, status)
        self.assertIn('backup-diff failed with exit status 3', output)
        self.assertFalse((self.stamp_dir / 'backup-diff.last-success').exists())

    def test_givenNoDumpRecipient_whenLogicalDumpRun_thenFailsWithoutStartingIt(self):
        # Given
        self.write_env(recipient='')
        self.call('boot')
        self.unlock()

        # When
        status, output = self.call('run', 'logical-dump')

        # Then
        self.assertEqual(1, status)
        self.assertIn('logical-dump needs HOOKRELAY_DUMP_RECIPIENT', output)
        self.assertEqual([], self.calls())


    def test_givenIfOverdue_whenTheJobAlreadySucceededSinceItsLastScheduledTime_thenSkippedWithoutStarting(self):
        # Given (a start of the unit by its timer, or by run-overdue, after another run succeeded)
        self.stamp('backup-diff', '2026-12-08T07:00')
        self.call('boot')
        self.unlock()

        # When
        status, output = self.call('run', '--if-overdue', 'backup-diff')

        # Then
        self.assertEqual(0, status)
        self.assertEqual([], self.calls())
        self.assertIn('backup-diff skipped', output)

    def test_givenIfOverdue_whenTheJobIsOverdue_thenItRuns(self):
        # Given the timer's start at the scheduled time: the last success is from before it
        self.stamp('backup-diff', '2026-12-07T01:40')
        self.call('boot')
        self.unlock()

        # When
        status, _ = self.call('run', '--if-overdue', 'backup-diff')

        # Then
        self.assertEqual(0, status)
        self.assertEqual(['pgbackrest.sh|backup diff'], [line.rsplit('|', 2)[0] for line in self.calls()])

    def test_givenSuccessStampFromTheFuture_whenIfOverdue_thenTheJobRunsAndTheSkewIsLogged(self):
        # Given (maintainer comment 3) a stamp written while the clock was three days ahead
        self.stamp('backup-diff', '2026-12-11T08:00')
        self.call('boot')
        self.unlock()

        # When
        status, output = self.call('run', '--if-overdue', 'backup-diff')
        _, report = self.call('status')

        # Then
        self.assertEqual(0, status, output)
        self.assertEqual(['pgbackrest.sh|backup diff'], [line.rsplit('|', 2)[0] for line in self.calls()])
        self.assertIn('backup-diff: its last success (2026-12-11T08:00:00Z) is later than now', output)
        self.assertIn('clock', output)
        diff = next(line for line in report.splitlines() if line.startswith('backup-diff'))
        self.assertNotIn('2026-12-11', diff)

    def test_givenRunWithoutIfOverdue_whenTheJobIsNotOverdue_thenItRunsAnyway(self):
        # Given (an extra run that the operator asks for)
        self.stamp('backup-diff', '2026-12-08T07:00')
        self.call('boot')
        self.unlock()

        # When
        status, _ = self.call('run', 'backup-diff')

        # Then
        self.assertEqual(0, status)
        self.assertEqual(1, len(self.calls()))


class JobLockWaitTest(HostFixture):

    # ==================== WAITING FOR THE JOB LOCK (PR #51 review, comments 2 and 5) ====================

    def hold_job_lock(self):
        held = open(self.state_dir / 'jobs.lock', 'a', encoding='ascii')
        self.addCleanup(held.close)
        fcntl.flock(held, fcntl.LOCK_EX)
        return held

    def test_givenLockHeldLongerThanTheBound_whenJobRun_thenFailsWithoutStartingIt(self):
        # Given an unlocked host whose job lock another job keeps
        self.call('boot')
        self.unlock()
        self.hold_job_lock()

        # When
        status, output = self.call('run', '--if-overdue', 'backup-verify')

        # Then: the job did not start, so neither the unit deadline nor its own budget cut it short
        bound = tool.lock_wait_bound(tool.job_named('backup-verify'))
        self.assertEqual(1, status)
        self.assertEqual([], self.calls())
        self.assertIn(f'backup-verify failed: the job lock stayed held for {bound} s', output)
        self.assertGreaterEqual(self.elapsed[0], bound)
        self.assertLess(self.elapsed[0], bound + 2 * tool.LOCK_POLL)
        self.assertFalse((self.stamp_dir / 'backup-verify.last-success').exists())

    def test_givenLockReleasedAfterHours_whenJobRun_thenItRunsWithItsWholeBudgetFromTheAcquisition(self):
        # Given the Sunday full backup holds the lock for five hours of the waiting verification
        self.call('boot')
        self.unlock()
        held = self.hold_job_lock()

        def release():
            if self.elapsed[0] >= 5 * 3600:
                fcntl.flock(held, fcntl.LOCK_UN)
        self.on_sleep = release
        timeouts = []
        real_popen = tool.subprocess.Popen

        class Popen(real_popen):
            def wait(self, timeout=None):
                timeouts.append(timeout)
                return super().wait(timeout)

        # When
        with mock.patch.object(tool.subprocess, 'Popen', Popen):
            status, output = self.call('run', '--if-overdue', 'backup-verify')

        # Then: the whole budget, and the in-container deadline, count from the lock acquisition
        self.assertEqual(0, status, output)
        budget = tool.job_named('backup-verify').timeout
        self.assertEqual([budget + tool.JOB_STOP_GRACE], timeouts)
        self.assertEqual([str(int(self.clock()) + budget)], (self.backup / 'deadline.log').read_text().split())
        self.assertEqual(['pgbackrest.sh|verify'], [line.rsplit('|', 2)[0] for line in self.calls()])

    def test_givenJobPastItsBudget_whenTheBackstopFires_thenTheWholeProcessGroupIsStoppedAndNoStamp(self):
        # Given (maintainer comment 2): a job whose wrapper and its child (the docker exec client)
        # outlive the budget; scaled down to one second
        self.call('boot')
        self.unlock()
        (self.backup / 'pgbackrest.sh.hang').touch()
        short = tool.Job('backup-diff', tool.DAYS[:6], '01:30', ('scripts/backup/pgbackrest.sh', 'backup', 'diff'), 1)

        # When
        with mock.patch.object(tool, 'JOBS', (short,)), mock.patch.object(tool, 'JOB_STOP_GRACE', 0), \
                mock.patch.object(tool, 'JOB_KILL_GRACE', 5):
            status, output = self.call('run', 'backup-diff')

        # Then
        self.assertEqual(1, status)
        self.assertIn('backup-diff failed: no result 0 s after its deadline (1 s); its process group was stopped', output)
        child = int((self.backup / 'child.pid').read_text())
        with self.assertRaises(ProcessLookupError):
            os.kill(child, 0)
        self.assertFalse((self.stamp_dir / 'backup-diff.last-success').exists())

    def test_givenFreeLock_whenJobRun_thenNoWait(self):
        # Given
        self.call('boot')
        self.unlock()

        # When
        status, _ = self.call('run', 'backup-diff')

        # Then
        self.assertEqual(0, status)
        self.assertEqual([], self.sleeps)


class SystemctlStartTest(unittest.TestCase):

    # ==================== STARTING A UNIT ====================

    def setUp(self):
        self.temporary = tempfile.TemporaryDirectory()
        self.bin = Path(self.temporary.name)
        self.log = self.bin / 'systemctl.log'
        (self.bin / 'systemctl').write_text(f'#!/bin/sh\nprintf \'%s\\n\' "$@" >> {shlex.quote(str(self.log))}\n'
                                            'exit "${FAKE_SYSTEMCTL_STATUS:-0}"\n')
        (self.bin / 'systemctl').chmod(0o755)

    def tearDown(self):
        self.temporary.cleanup()

    def test_givenSystemctl_whenAUnitIsStarted_thenItWaitsForTheJobAndReturnsItsResult(self):
        for status in (0, 1, 5):
            with self.subTest(status=status):
                # Given
                environment = dict(os.environ, PATH=f'{self.bin}{os.pathsep}{os.environ["PATH"]}',
                                   FAKE_SYSTEMCTL_STATUS=str(status))
                self.log.unlink(missing_ok=True)

                # When
                with mock.patch.dict(os.environ, environment, clear=True), redirect_stdout(io.StringIO()):
                    result = tool.systemctl_start('hookrelay-job@backup-diff.service')

                # Then: `systemctl start` (no --no-block) of a oneshot unit returns when the job ended
                self.assertEqual(status, result)
                self.assertEqual(['start', 'hookrelay-job@backup-diff.service'], self.log.read_text().split())

    def test_givenNoSystemctl_whenAUnitIsStarted_thenAFailureIsLogged(self):
        # Given
        output = io.StringIO()

        # When
        with mock.patch.object(tool, 'SYSTEMCTL', str(self.bin / 'missing')), redirect_stdout(output):
            result = tool.systemctl_start('hookrelay-job@backup-diff.service')

        # Then
        self.assertEqual(1, result)
        self.assertIn('cannot start hookrelay-job@backup-diff.service', output.getvalue())

    def test_givenDefaultHost_whenCreated_thenItStartsUnitsWithSystemctl(self):
        # Given / When
        host = tool.Host()

        # Then
        self.assertIs(tool.systemctl_start, host.start_unit)
        self.assertEqual('systemctl', tool.SYSTEMCTL)


class OverdueTest(HostFixture):

    # ==================== OVERDUE JOBS AFTER AN UNLOCK ====================

    def test_givenStampsOfYesterday_whenUnlockedToday_thenOverdueJobsRunOnceAndNotTwice(self):
        # Given Tuesday 08:00: yesterday's first unlock ran every daily job, the last Sunday's ran the weekly ones
        for name in ('backup-diff', 'logical-dump', 'rabbitmq-export'):
            self.stamp(name, '2026-12-07T08:05')
        for name in ('backup-full', 'backup-verify'):
            self.stamp(name, '2026-12-06T09:00')
        self.call('boot')
        self.unlock()

        # When
        first, output = self.call('run-overdue')
        second, _ = self.call('run-overdue')

        # Then the three daily jobs ran once each; the weekly ones were not due
        self.assertEqual((0, 0), (first, second))
        self.assertEqual(['pgbackrest.sh|backup diff', f'pg-dump.sh|--recipient {RECIPIENT} --upload --out-dir '
                          '/var/backups/hookrelay', 'rabbitmq-export-definitions.sh|--out-dir /var/backups/hookrelay'],
                         [line.rsplit('|', 2)[0] for line in self.calls()])
        self.assertIn('overdue jobs: backup-diff, logical-dump, rabbitmq-export succeeded', output)

    def test_givenOverdueJobs_whenRunOverdue_thenEachStartsThroughItsUnitInTheOrderOfTheTable(self):
        # Given Tuesday 08:00 with yesterday's daily stamps and this week's weekly ones
        for name in ('backup-diff', 'logical-dump', 'rabbitmq-export'):
            self.stamp(name, '2026-12-07T08:05')
        for name in ('backup-full', 'backup-verify'):
            self.stamp(name, '2026-12-06T09:00')
        self.call('boot')
        self.unlock()

        # When
        status, _ = self.call('run-overdue')

        # Then: through systemd (journaled, independent of the operator's SSH session), one after another
        self.assertEqual(0, status)
        self.assertEqual(['hookrelay-job@backup-diff.service', 'hookrelay-job@logical-dump.service',
                          'hookrelay-job@rabbitmq-export.service'], self.units)

    def test_givenTimerRunOfTheSameJobHoldsTheJobLock_whenRunOverdue_thenItWaitsAndDoesNotRunTheJobAgain(self):
        # Given only the logical dump overdue, and a timer-started run of it holding jobs.lock
        for name in tool.JOB_NAMES:
            self.stamp(name, '2026-12-08T07:00')
        self.stamp('logical-dump', '2026-12-07T08:05')
        self.call('boot')
        self.unlock()
        held = open(self.state_dir / 'jobs.lock', 'a', encoding='ascii')
        self.addCleanup(held.close)
        fcntl.flock(held, fcntl.LOCK_EX)

        def timer_run_succeeds():
            # while run-overdue waits, the timer's run succeeds and releases the lock
            self.stamp('logical-dump', '2026-12-08T08:00')
            fcntl.flock(held, fcntl.LOCK_UN)
        self.on_sleep = timer_run_succeeds

        # When
        status, output = self.call('run-overdue')

        # Then the job is not started a second time
        self.assertEqual(0, status, output)
        self.assertEqual(1, len(self.sleeps), 'run-overdue never waited for the job lock')
        self.assertEqual([], self.calls())
        self.assertIn('logical-dump skipped: it succeeded at 2026-12-08T08:00:00Z', output)

    def test_givenUnitFailsOrIsRefused_whenRunOverdue_thenReportedAsFailedOrRefused(self):
        for label, outcome, expected_status, expected_text in (
                ('failed', 'fail', 1, 'failed: logical-dump'),
                ('locked again meanwhile', 'lock', 75, 'refused (locked): logical-dump')):
            with self.subTest(label):
                # Given only the logical dump overdue
                for name in tool.JOB_NAMES:
                    self.stamp(name, '2026-12-08T07:00')
                self.stamp('logical-dump', '2026-12-07T08:05')
                self.call('boot')
                self.unlock()

                def start_unit(unit, outcome=outcome):
                    if outcome == 'lock':
                        self.host.lock()
                    return 1

                self.host.start_unit = start_unit

                # When
                status, output = self.call('run-overdue')

                # Then
                self.assertEqual(expected_status, status)
                self.assertIn(expected_text, output)

    def test_givenSuccessAfterTheLastScheduledTime_whenUnlocked_thenNothingRuns(self):
        # Given every job succeeded after its last scheduled time
        for name in tool.JOB_NAMES:
            self.stamp(name, '2026-12-08T07:00')
        self.call('boot')
        self.unlock()

        # When
        status, output = self.call('run-overdue')

        # Then
        self.assertEqual(0, status)
        self.assertEqual([], self.calls())
        self.assertIn('overdue jobs: none ran', output)

    def test_givenHostOffOverSunday_whenUnlockedOnMonday_thenTheFullBackupAlsoSatisfiesTheDifferential(self):
        # Given Monday 08:00, last backups on Saturday
        self.clock.set('2026-12-07T08:00')
        for name in tool.JOB_NAMES:
            self.stamp(name, '2026-12-05T08:00')
        self.call('boot')
        self.unlock()

        # When
        status, _ = self.call('run-overdue')

        # Then: full, dump, export and verify; no differential right after the full backup
        self.assertEqual(0, status)
        self.assertEqual(['pgbackrest.sh|backup full', 'pg-dump.sh', 'rabbitmq-export-definitions.sh',
                          'pgbackrest.sh|verify'],
                         [line.split('|')[0] + ('|' + line.split('|')[1] if line.startswith('pgbackrest') else '')
                          for line in self.calls()])

    def test_givenNoStampAtAll_whenUnlocked_thenEveryJobIsOverdue(self):
        # Given a host whose jobs never succeeded
        self.call('boot')
        self.unlock()

        # When
        self.call('run-overdue')

        # Then backup-diff is satisfied by the full backup that ran first
        self.assertEqual(4, len(self.calls()))

    def test_givenLockedHost_whenRunOverdue_thenEveryOverdueJobIsRefusedAndNoneStarts(self):
        # Given
        self.call('boot')

        # When
        status, output = self.call('run-overdue')

        # Then
        self.assertEqual(75, status)
        self.assertEqual([], self.calls())
        self.assertIn('refused (locked): backup-full', output)

    def test_givenOneOverdueJobFails_whenRunOverdue_thenTheOthersStillRunAndTheResultIsAFailure(self):
        # Given
        self.call('boot')
        self.unlock()
        (self.backup / 'pg-dump.sh.status').write_text('1\n')

        # When
        status, output = self.call('run-overdue')

        # Then
        self.assertEqual(1, status)
        self.assertIn('failed: logical-dump', output)
        self.assertIn('rabbitmq-export-definitions.sh|--out-dir /var/backups/hookrelay|' + str(self.secrets)
                      + '|hookrelaybeta', self.calls())

    def test_givenStatus_whenPrinted_thenOverdueJobsAreMarked(self):
        # Given
        self.stamp('backup-diff', '2026-12-07T08:05')
        self.stamp('backup-full', '2026-12-08T07:00')
        self.call('boot')

        # When
        status, output = self.call('status')

        # Then
        self.assertEqual(0, status)
        self.assertIn('host: LOCKED', output)
        diff = next(line for line in output.splitlines() if line.startswith('backup-diff'))
        self.assertIn('ok', diff.split())
        dump = next(line for line in output.splitlines() if line.startswith('logical-dump'))
        self.assertIn('OVERDUE', dump)


class StorageCheckTest(HostFixture):

    # ==================== PERIODIC STORAGE CHECK (maintainer comment 15) ====================

    FAKE_CHECKER = """import os, sys
directory = os.path.dirname(os.path.abspath(__file__))
with open(os.path.join(directory, 'checker.log'), 'a') as log:
    log.write(' '.join(sys.argv[1:]) + '\\n')
status_file = os.path.join(directory, 'checker.status')
if os.path.exists(status_file):
    print('check-secret-storage: swap file /mnt/swapfile is active and not encrypted', file=sys.stderr)
    sys.exit(int(open(status_file).read()))
print('check-secret-storage: ok')
"""

    def setUp(self):
        super().setUp()
        self.bin = self.checkout / 'deploy' / 'bin'
        self.bin.mkdir(parents=True)
        (self.bin / 'check-secret-storage.py').write_text(self.FAKE_CHECKER)

    def test_givenSafeStorage_whenChecked_thenMetricOneWithTheTime(self):
        # Given
        self.call('boot')

        # When
        status, output = self.call('check-storage')

        # Then: the configured directory is checked, whether the host is locked or not
        self.assertEqual(0, status, output)
        self.assertEqual([f'--path {self.secrets}'], (self.bin / 'checker.log').read_text().splitlines())
        self.assertEqual(1, self.metric('hookrelay_host_secret_storage_ok'))
        self.assertEqual(utc('2026-12-08T08:00'), self.metric('hookrelay_host_secret_storage_checked_timestamp_seconds'))

    def test_givenSwapTurnedOnAfterTheUnlock_whenChecked_thenMetricZeroAndTheReasonLogged(self):
        # Given an unlocked host on which someone ran swapon afterwards
        self.call('boot')
        self.unlock()
        (self.bin / 'checker.status').write_text('1\n')

        # When
        status, output = self.call('check-storage')

        # Then
        self.assertEqual(1, status)
        self.assertIn('the secret storage check refused', output)
        self.assertEqual(0, self.metric('hookrelay_host_secret_storage_ok'))
        self.assertEqual(1, self.metric('hookrelay_host_unlocked'))

    def test_givenUnusableEnvironmentFile_whenChecked_thenTheDefaultDirectoryIsCheckedAndReported(self):
        # Given an environment file writable by others: its HOOKRELAY_SECRETS_DIR is not used
        (self.checkout / 'deploy' / '.env.prod').chmod(0o666)
        self.call('boot')

        # When
        status, _ = self.call('check-storage')

        # Then
        self.assertEqual(0, status)
        self.assertEqual(['--path /run/hookrelay/secrets'], (self.bin / 'checker.log').read_text().splitlines())

    def test_givenCheckUnits_whenParsed_thenEveryFifteenMinutesFromFiveMinutesAfterTheBoot(self):
        # Given
        timer = parse_unit((UNITS / 'hookrelay-storage-check.timer').read_text())
        service = parse_unit((UNITS / 'hookrelay-storage-check.service').read_text())

        # When
        start = values(service, 'Service', 'ExecStart')

        # Then
        self.assertEqual(['/opt/hookrelay/deploy/bin/host-state.py check-storage'], start)
        self.assertEqual(['oneshot'], values(service, 'Service', 'Type'))
        self.assertEqual(['5min'], values(timer, 'Timer', 'OnBootSec'))
        self.assertEqual(['15min'], values(timer, 'Timer', 'OnUnitActiveSec'))
        self.assertEqual(['hookrelay-storage-check.service'], values(timer, 'Timer', 'Unit'))
        self.assertEqual(['timers.target'], values(timer, 'Install', 'WantedBy'))


class MetricsFormatTest(HostFixture):

    # ==================== METRICS FILE ====================

    def test_givenState_whenMetricsWritten_thenEverySampleHasHelpTypeAndATaskLabelNeverJob(self):
        # Given
        self.call('boot')

        # When
        text = (self.state_dir / 'hookrelay-host.prom').read_text()

        # Then
        samples = [line for line in text.splitlines() if not line.startswith('#')]
        families = {re.match(r'^([a-z_]+)', line).group(1) for line in samples}
        self.assertEqual({'hookrelay_host_unlocked', 'hookrelay_host_boot_time_seconds',
                          'hookrelay_host_last_unlock_timestamp_seconds', 'hookrelay_host_task_refusals_total',
                          'hookrelay_host_task_last_success_timestamp_seconds'}, families)
        for family in families:
            self.assertIn(f'# HELP {family} ', text)
            self.assertIn(f'# TYPE {family} ', text)
        self.assertNotIn('job=', text)
        self.assertEqual(3 + 2 * len(tool.JOB_NAMES), len(samples))  # no storage check ran yet
        self.assertTrue(text.endswith('\n'))


if __name__ == '__main__':
    unittest.main()
