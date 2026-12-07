#!/usr/bin/env python3
"""Lock state of the beta host and its scheduled jobs (remediation step R8.4b, ADR-025).

The rendered secrets live in tmpfs (/run/hookrelay/secrets), so after every boot the host is LOCKED:
nothing that needs a secret can run until the operator unlocks it (deploy/bin/unlock.sh renders the
secrets from the identity it reads on standard input and runs deploy/bin/deploy.sh, which records
the unlock here). While the host is locked every scheduled job refuses to run, and each refusal is
logged and counted; after a successful unlock every job that is overdue by its own success record
runs once (docs/operations/backup-restore.md, "Schedules").

  host-state.py boot                  locked for this boot (hookrelay-host-state.service); a second
                                      call in the same boot changes nothing
  host-state.py mark-unlocked         a deployment of this boot succeeded (deploy/bin/deploy.sh, which
                                      passes its environment file: --env-file); records that file too
  host-state.py lock                  locked again without a reboot (docs/runbooks/host-unlock.md, Rollback)
  host-state.py require-unlocked JOB  exit 0 when the host is unlocked; otherwise log, count and exit 75
                                      (ExecStartPre of deploy/systemd/hookrelay-job@.service)
  host-state.py run [--if-overdue] JOB
                                      run JOB when the host is unlocked and record its success; with
                                      --if-overdue (ExecStart of hookrelay-job@.service) only if it is
                                      still overdue once the job lock is held, so a run that waited for
                                      another run of the same job does not repeat it. Without it the
                                      job runs regardless (an extra run the operator asks for). The
                                      wait for the job lock is bounded (lock_wait_bound below)
  host-state.py run-overdue           for every job whose last success is older than its most recent
                                      scheduled time, in the order of JOBS and one after another:
                                      `systemctl start hookrelay-job@<job>.service`, which waits until
                                      the job ended and fails when it failed (deploy/bin/unlock.sh).
                                      The jobs run under systemd: journaled, and a closed SSH session
                                      of the operator does not stop the one in progress
  host-state.py status                the lock state and, per job, last success, last scheduled time
                                      and whether it is overdue
  host-state.py check-storage         deploy/bin/check-secret-storage.py on HOOKRELAY_SECRETS_DIR, locked
                                      or not (deploy/systemd/hookrelay-storage-check.timer, every 15
                                      minutes): swap turned on, or an identity copied to disk, after the
                                      unlock is caught between deployments; exit 1 when it refuses

Options (before the command): --state-dir (default /run/hookrelay/state, tmpfs: the lock state and
the refusal counts end with the boot), --stamp-dir (default /var/lib/hookrelay/jobs, on disk: one
<job>.last-success file per job), --checkout (default: the repository holding this script; its
scripts/backup/ are used), --env-file (default HOOKRELAY_ENV_FILE, as for deploy.sh and unlock.sh).

The environment file. mark-unlocked records the file the deployment used (--env-file, else
HOOKRELAY_ENV_FILE, else <checkout>/deploy/.env.prod) in the state of this boot. Every other command
reads --env-file or HOOKRELAY_ENV_FILE when one is given, else the recorded file, else
<checkout>/deploy/.env.prod: a scheduled job, which systemd starts without either, reads the settings
the deployment of this boot was checked with. The file must be a regular file owned by the caller
(root on the host) and not writable by group or others, as deploy.sh requires; otherwise its settings
are not used and the host counts as locked. `lock` and a reboot forget the recorded file.

Unlocked means both: the state file of this boot (boot id /proc/sys/kernel/random/boot_id) records a
successful deployment, and HOOKRELAY_SECRETS_DIR of the environment file is a directory that holds files.
"Overdue" never uses systemd's timer stamp: Persistent=true records a timer's trigger, not the job's
result, so a catch-up run that is refused at boot is lost to systemd (verified with systemd 255).
A differential backup is also satisfied by a later full backup.

Machine-readable state, rewritten on every change: <state-dir>/hookrelay-host.prom in Prometheus's
text format, for a node-exporter textfile collector once the beta runs Prometheus (docs/observability.md,
"Host lock state"): hookrelay_host_unlocked (0 or 1), hookrelay_host_boot_time_seconds,
hookrelay_host_last_unlock_timestamp_seconds (0 while locked),
hookrelay_host_task_refusals_total{task} (since the boot) and
hookrelay_host_task_last_success_timestamp_seconds{task} (0 when none is recorded), and once
check-storage ran in this boot hookrelay_host_secret_storage_ok (0 or 1) and
hookrelay_host_secret_storage_checked_timestamp_seconds. The label is "task", not "job", which
Prometheus reserves for the scrape job.

Exit status: 0 success, 1 a job failed, 2 usage error, 75 refused because the host is locked.
Linux only (boot id and /proc/stat). Standard library only; prints no secret.
"""
import argparse
import fcntl
import json
import os
import re
import signal
import stat
import subprocess
import sys
import time
from dataclasses import dataclass
from datetime import datetime, timedelta, timezone
from pathlib import Path

CHECKOUT = Path(__file__).resolve().parents[2]
STATE_DIR = Path('/run/hookrelay/state')
STAMP_DIR = Path('/var/lib/hookrelay/jobs')
BOOT_ID = Path('/proc/sys/kernel/random/boot_id')
PROC_STAT = Path('/proc/stat')
METRICS_FILE = 'hookrelay-host.prom'
STATE_FILE = 'state.json'
REFUSED = 75
SYSTEMCTL = 'systemctl'
DAYS = ('Mon', 'Tue', 'Wed', 'Thu', 'Fri', 'Sat', 'Sun')
SETTING = re.compile(r'^([A-Z][A-Z0-9_]*)=(.*)$')
PLACEHOLDER = re.compile(r'^\{([A-Z][A-Z0-9_]*)\}$')
DUMPS = '/var/backups/hookrelay'
DEFAULT_SECRETS_DIR = '/run/hookrelay/secrets'


@dataclass(frozen=True)
class Job:
    name: str
    days: tuple
    at: str
    command: tuple
    timeout: int
    satisfied_by: tuple = ()


# The schedule of docs/operations/backup-restore.md (UTC). The timers of deploy/systemd carry the same
# OnCalendar (scripts/test_host_state.py compares them); run-overdue runs the jobs in this order.
JOBS = (
    Job('backup-full', ('Sun',), '01:30', ('scripts/backup/pgbackrest.sh', 'backup', 'full'), 6 * 3600),
    Job('backup-diff', DAYS[:6], '01:30', ('scripts/backup/pgbackrest.sh', 'backup', 'diff'), 3 * 3600,
        satisfied_by=('backup-full',)),
    Job('logical-dump', DAYS, '02:15', ('scripts/backup/pg-dump.sh', '--recipient', '{HOOKRELAY_DUMP_RECIPIENT}',
                                        '--upload', '--out-dir', DUMPS), 3 * 3600),
    Job('rabbitmq-export', DAYS, '02:45', ('scripts/backup/rabbitmq-export-definitions.sh', '--out-dir', DUMPS),
        15 * 60),
    Job('backup-verify', ('Sun',), '03:30', ('scripts/backup/pgbackrest.sh', 'verify'), 6 * 3600),
)
JOB_NAMES = tuple(job.name for job in JOBS)

# The jobs share one lock (jobs.lock), so a job may wait for the others. While one job waits, each
# other job holds the lock at most once (systemd runs one instance of a unit at a time, and a job
# that just succeeded is not overdue) and for at most its own budget, plus a little for starting
# and stamping. The wait is bounded by exactly that; a job whose wait runs out fails before it
# starts (no success stamp: it runs at its next timer or the next unlock), and its own budget
# (Job.timeout) counts from the moment it holds the lock. TimeoutStartSec of
# deploy/systemd/hookrelay-job@.service is at least the largest bound plus budget plus a margin
# (scripts/test_host_state.py checks it), so systemd never stops a job inside its own budget.
LOCK_POLL = 5
LOCK_WAIT_MARGIN = 15 * 60
# A job's budget ends at its deadline, HOOKRELAY_JOB_DEADLINE: the job scripts run their in-container
# command under `timeout -k 60` to it (scripts/backup/deadline.sh), because stopping the docker exec
# client on the host does not stop the process in the container. host-state.py's own backstop waits
# JOB_STOP_GRACE more seconds (the in-container TERM, its KILL 60 s later, the client's exit), then
# sends TERM to the job's whole process group and KILL after JOB_KILL_GRACE.
JOB_STOP_GRACE = 90
JOB_KILL_GRACE = 30


def job_bound(job):
    """Seconds a job holds jobs.lock at most."""
    return job.timeout + JOB_STOP_GRACE + JOB_KILL_GRACE


def lock_wait_bound(job):
    """Seconds a job waits for jobs.lock at most: every other job's bound once, plus a margin."""
    return sum(job_bound(other) for other in JOBS if other.name != job.name) + LOCK_WAIT_MARGIN


def stop_process_group(process):
    """TERM to the job's process group (its wrapper and the docker clients), KILL if it lingers."""
    for signal_number, grace in ((signal.SIGTERM, JOB_KILL_GRACE), (signal.SIGKILL, None)):
        try:
            os.killpg(process.pid, signal_number)
        except ProcessLookupError:
            break
        try:
            process.wait(timeout=grace)
            break
        except subprocess.TimeoutExpired:
            continue


def job_named(name):
    return next(job for job in JOBS if job.name == name)


def on_calendar(job):
    """The systemd OnCalendar expression of a job's schedule."""
    if job.days == DAYS:
        days = ''
    else:
        first, last = DAYS.index(job.days[0]), DAYS.index(job.days[-1])
        contiguous = job.days == DAYS[first:last + 1]
        days = (f'{job.days[0]}..{job.days[-1]} ' if contiguous and len(job.days) > 2
                else ','.join(job.days) + ' ')
    return f'{days}*-*-* {job.at}:00 UTC'


def previous_run(job, now):
    """The most recent scheduled time of a job at or before now (an aware UTC datetime)."""
    hour, minute = (int(part) for part in job.at.split(':'))
    for back in range(8):
        day = (now - timedelta(days=back)).date()
        if DAYS[day.weekday()] in job.days:
            scheduled = datetime(day.year, day.month, day.day, hour, minute, tzinfo=timezone.utc)
            if scheduled <= now:
                return scheduled
    raise ValueError(f'{job.name} has no scheduled day')


def env_file_problem(path):
    """Why the environment file must not be used, or None: it must be a regular file (not a
    symbolic link) owned by the caller and not writable by group or others (deploy.sh's rule)."""
    try:
        status = os.lstat(path)
    except OSError:
        return f'{path} is missing'
    if not stat.S_ISREG(status.st_mode):
        return f'{path} is not a regular file'
    if status.st_uid != os.geteuid():
        return f'{path} is not owned by uid {os.geteuid()}'
    if status.st_mode & 0o022:
        return f'{path} is writable by group or others'
    return None


def read_settings(path):
    """KEY=VALUE lines of the environment file (the format deploy.sh enforces)."""
    settings = {}
    try:
        text = Path(path).read_text(encoding='utf-8')
    except OSError:
        return settings
    for line in text.splitlines():
        match = SETTING.match(line)
        if match:
            settings[match.group(1)] = match.group(2)
    return settings


def read_boot_id():
    try:
        return BOOT_ID.read_text(encoding='ascii').strip()
    except OSError:
        raise SystemExit(f'host-state: cannot read {BOOT_ID}; this tool runs on the Linux host only') from None


def read_boot_time():
    try:
        for line in PROC_STAT.read_text(encoding='ascii').splitlines():
            if line.startswith('btime '):
                return int(line.split()[1])
    except (OSError, ValueError):
        pass
    return int(time.time())


def write_atomic(path, text, mode=0o644):
    temporary = path.with_name(f'.{path.name}.{os.getpid()}.tmp')
    with open(temporary, 'w', encoding='utf-8') as file:
        file.write(text)
    os.chmod(temporary, mode)
    os.replace(temporary, path)


def log(message):
    print(f'host-state: {message}', flush=True)


def unit_of(name):
    return f'hookrelay-job@{name}.service'


def systemctl_start(unit):
    """`systemctl start UNIT`: for a oneshot unit it returns once the job ended, non-zero when it
    failed (a refused precondition included). If the caller is stopped meanwhile, systemd finishes
    the job; a start while the unit already runs (its timer) joins that run instead of a second."""
    try:
        return subprocess.run([SYSTEMCTL, 'start', unit], check=False).returncode
    except OSError as error:
        log(f'cannot start {unit}: {error.strerror}')
        return 1


class Host:
    """The lock state and the jobs of one host; the clock, the boot identity and every path are
    injectable for scripts/test_host_state.py."""

    def __init__(self, state_dir=STATE_DIR, stamp_dir=STAMP_DIR, checkout=CHECKOUT, now=time.time,
                 boot_id=read_boot_id, boot_time=read_boot_time, start_unit=systemctl_start, env_file=None,
                 monotonic=time.monotonic, sleep=time.sleep):
        self.state_dir = Path(state_dir)
        self.stamp_dir = Path(stamp_dir)
        self.checkout = Path(checkout)
        self.default_env_file = self.checkout / 'deploy' / '.env.prod'
        self.selected_env_file = Path(env_file).absolute() if env_file else None
        self.now = now
        self.boot_id = boot_id
        self.boot_time = boot_time
        self.start_unit = start_unit
        self.monotonic = monotonic
        self.sleep = sleep

    # ==================== STATE ====================

    def _lock(self, name, wait=None):
        """The open, exclusively locked file; with wait (seconds) None once that much time passed
        without the lock (polled every LOCK_POLL seconds: flock(2) has no timeout)."""
        self.state_dir.mkdir(mode=0o755, parents=True, exist_ok=True)
        # mkdir's mode is reduced by the umask (unlock.sh runs with 077): the textfile collector, a
        # non-root node exporter, must list the directory.
        os.chmod(self.state_dir, 0o755)
        handle = open(self.state_dir / name, 'a', encoding='ascii')
        os.chmod(self.state_dir / name, 0o600)
        if wait is None:
            fcntl.flock(handle, fcntl.LOCK_EX)
            return handle
        deadline = self.monotonic() + wait
        while True:
            try:
                fcntl.flock(handle, fcntl.LOCK_EX | fcntl.LOCK_NB)
                return handle
            except BlockingIOError:
                if self.monotonic() >= deadline:
                    handle.close()
                    return None
                self.sleep(LOCK_POLL)

    def _load(self):
        """The state of this boot; a missing, unreadable or earlier boot's state is a locked one."""
        boot_id = self.boot_id()
        try:
            state = json.loads((self.state_dir / STATE_FILE).read_text(encoding='utf-8'))
        except (OSError, ValueError):
            state = None
        if not isinstance(state, dict) or state.get('boot_id') != boot_id:
            state = {'boot_id': boot_id, 'boot_time': self.boot_time(), 'unlocked_at': None, 'refusals': {}}
        return state

    def _save(self, state):
        write_atomic(self.state_dir / STATE_FILE, json.dumps(state, sort_keys=True) + '\n')
        write_atomic(self.state_dir / METRICS_FILE, self.metrics(state))

    def _update(self, change):
        with self._lock('state.lock'):
            state = self._load()
            change(state)
            self._save(state)
            return state

    def env_file(self):
        """The selected file, else the one the deployment of this boot recorded, else the default."""
        if self.selected_env_file:
            return self.selected_env_file
        recorded = self._load().get('env_file')
        return Path(recorded) if isinstance(recorded, str) and recorded.startswith('/') else self.default_env_file

    def settings(self):
        """(settings, problem): the trusted environment file's settings, or {} and why not."""
        path = self.env_file()
        problem = env_file_problem(path)
        return ({}, problem) if problem else (read_settings(path), None)

    def secrets_dir(self):
        return self.settings()[0].get('HOOKRELAY_SECRETS_DIR', '')

    def secrets_rendered(self):
        directory = self.secrets_dir()
        try:
            return bool(directory) and Path(directory).is_dir() and any(Path(directory).iterdir())
        except OSError:
            return False

    def unlocked(self, state):
        return state.get('unlocked_at') is not None and self.secrets_rendered()

    def boot(self):
        state = self._update(lambda state: None)
        log(f'boot {state["boot_id"]}: the host is {"unlocked" if self.unlocked(state) else "locked"}')
        return 0

    def mark_unlocked(self):
        stamp = int(self.now())
        env_file = str(self.selected_env_file or self.default_env_file)
        state = self._update(lambda state: state.update(unlocked_at=stamp, env_file=env_file))
        if not self.unlocked(state):
            problem = self.settings()[1]
            log(f'a deployment was recorded, but '
                + (f'its environment file is not used: {problem}' if problem else
                   f'HOOKRELAY_SECRETS_DIR ({self.secrets_dir() or "unset"}) of {env_file} holds no rendered secrets')
                + ': the host stays locked')
            return 1
        log(f'unlocked at {iso(stamp)} (environment file {env_file})')
        return 0

    def lock(self):
        def forget(state):
            state.update(unlocked_at=None)
            state.pop('env_file', None)
        self._update(forget)
        log('locked: the scheduled jobs refuse to run until the next successful deployment')
        return 0

    def refuse(self, name):
        def count(state):
            state['refusals'][name] = state['refusals'].get(name, 0) + 1
        state = self._update(count)
        problem = self.settings()[1]
        reason = ('no successful deploy/bin/deploy.sh since the boot at ' + iso(state['boot_time'])
                  if state.get('unlocked_at') is None else
                  f'its environment file is not used: {problem}' if problem else
                  f'HOOKRELAY_SECRETS_DIR ({self.secrets_dir() or "unset"}) holds no rendered secrets')
        log(f'refusing {name}: the host is locked ({reason}); deploy/bin/unlock.sh runs it once the host '
            f'is unlocked if it is overdue (refusal {state["refusals"][name]} since the boot)')
        return REFUSED

    def require_unlocked(self, name):
        if self.unlocked(self._load()):
            return 0
        return self.refuse(name)

    # ==================== JOBS ====================

    def last_success(self, name):
        try:
            return int((self.stamp_dir / f'{name}.last-success').read_text(encoding='ascii').split()[0])
        except (OSError, ValueError, IndexError):
            return None

    def satisfied_at(self, job):
        """The latest success that satisfies the job; a stamp later than now does not count."""
        now = self.now()
        stamps = [stamp for stamp in (self.last_success(name) for name in (job.name,) + job.satisfied_by)
                  if stamp is not None and stamp <= now]
        return max(stamps) if stamps else None

    def overdue(self, job):
        now = self.now()
        for name in (job.name,) + job.satisfied_by:
            stamp = self.last_success(name)
            if stamp is not None and stamp > now:
                # Written while the clock was ahead (an RTC or NTP correction after the boot): it would
                # silence the job until real time catches up, so it is not counted.
                log(f'{name}: its last success ({iso(stamp)}) is later than now ({iso(now)}): the clock was '
                    f'ahead when it was recorded; it does not count, so {job.name} is due by its schedule')
        due = previous_run(job, datetime.fromtimestamp(now, tz=timezone.utc))
        satisfied = self.satisfied_at(job)
        return satisfied is None or satisfied < due.timestamp()

    def command(self, job):
        settings, problem = self.settings()
        if problem:
            raise LookupError(f'{job.name} cannot read its settings: {problem}')
        command = []
        for part in job.command:
            placeholder = PLACEHOLDER.match(part)
            if placeholder:
                value = settings.get(placeholder.group(1), '')
                if not value:
                    raise LookupError(f'{job.name} needs {placeholder.group(1)} in {self.env_file()}')
                command.append(value)
            else:
                command.append(part)
        command[0] = str(self.checkout / command[0])
        environment = {'PATH': os.environ.get('PATH', '/usr/sbin:/usr/bin:/sbin:/bin'),
                       'HOME': os.environ.get('HOME', '/root'), 'LANG': 'C.UTF-8'}
        for name in ('HOOKRELAY_SECRETS_DIR', 'HOOKRELAY_BACKUP_AZURE_ACCOUNT'):
            if settings.get(name):
                environment[name] = settings[name]
        return command, environment

    def run(self, name, only_if_overdue=False):
        job = job_named(name)
        bound = lock_wait_bound(job)
        lock = self._lock('jobs.lock', wait=bound)
        if lock is None:
            log(f'{name} failed: the job lock stayed held for {bound} s (another job runs longer than its '
                'budget, or a run outside the schedule); it did not start and runs at its next timer or unlock')
            return 1
        with lock:
            if not self.unlocked(self._load()):
                return self.refuse(name)
            if only_if_overdue and not self.overdue(job):
                # Decided under the lock: another run of the job (its timer's, or run-overdue's)
                # succeeded while this one waited for the lock.
                log(f'{name} skipped: it succeeded at {iso(self.satisfied_at(job))}, after its last '
                    'scheduled time')
                return 0
            try:
                command, environment = self.command(job)
            except LookupError as error:
                log(f'{name} failed: {error}')
                return 1
            started = self.now()
            environment['HOOKRELAY_JOB_DEADLINE'] = str(int(started) + job.timeout)
            log(f'{name} started')
            try:
                # A session of its own: the backstop below stops the wrapper and all its children.
                process = subprocess.Popen(command, env=environment, cwd=self.checkout, start_new_session=True)
            except OSError as error:
                log(f'{name} failed: {error.strerror}')
                return 1
            try:
                status = process.wait(timeout=job.timeout + JOB_STOP_GRACE)
            except subprocess.TimeoutExpired:
                stop_process_group(process)
                log(f'{name} failed: no result {JOB_STOP_GRACE} s after its deadline ({job.timeout} s); its '
                    'process group was stopped')
                return 1
            if status != 0:
                log(f'{name} failed with exit status {status}')
                return 1
            stamp = int(self.now())
            self.stamp_dir.mkdir(mode=0o755, parents=True, exist_ok=True)
            write_atomic(self.stamp_dir / f'{name}.last-success', f'{stamp} {iso(stamp)}\n')
            log(f'{name} succeeded in {round(self.now() - started)} s')
        self._update(lambda state: None)
        return 0

    def run_overdue(self):
        failed, refused, ran = [], [], []
        for job in JOBS:
            if not self.overdue(job):
                continue
            log(f'{job.name} is overdue: starting {unit_of(job.name)} (journalctl --unit {unit_of(job.name)})')
            if self.start_unit(unit_of(job.name)) == 0:
                ran.append(job.name)
            elif not self.unlocked(self._load()):
                refused.append(job.name)
            else:
                failed.append(job.name)
        log('overdue jobs: ' + (', '.join(ran) + ' succeeded' if ran else 'none ran')
            + (f'; failed: {", ".join(failed)}' if failed else '')
            + (f'; refused (locked): {", ".join(refused)}' if refused else ''))
        if failed:
            return 1
        return REFUSED if refused else 0

    def check_storage(self):
        """The storage rules of check-secret-storage.py, again after the unlock: tmpfs pages can be
        swapped out the moment someone turns on swap. Checks HOOKRELAY_SECRETS_DIR (the default
        directory when the environment file cannot be used); its findings go to the journal."""
        directory = self.secrets_dir() or DEFAULT_SECRETS_DIR
        checker = self.checkout / 'deploy' / 'bin' / 'check-secret-storage.py'
        try:
            safe = subprocess.run([sys.executable, str(checker), '--path', directory], check=False,
                                  timeout=120).returncode == 0
        except (OSError, subprocess.TimeoutExpired) as error:
            log(f'cannot run {checker}: {error}')
            safe = False
        stamp = int(self.now())
        self._update(lambda state: state.update(storage_ok=safe, storage_checked_at=stamp))
        if not safe:
            log(f'the secret storage check refused {directory} (above): rendered secrets may reach a disk; '
                'docs/runbooks/host-unlock.md, Actions')
            return 1
        log(f'secret storage of {directory} checked')
        return 0

    def status(self):
        state = self._load()
        unlocked = self.unlocked(state)
        print(f'host: {"unlocked at " + iso(state["unlocked_at"]) if unlocked else "LOCKED"}; booted '
              f'{iso(state["boot_time"])}; secrets directory {self.secrets_dir() or "unset"} '
              f'{"rendered" if self.secrets_rendered() else "empty or missing"}; environment file '
              f'{self.env_file()}' + (f' NOT USED ({self.settings()[1]})' if self.settings()[1] else ''))
        now = datetime.fromtimestamp(self.now(), tz=timezone.utc)
        for job in JOBS:
            satisfied = self.satisfied_at(job)
            print(f'{job.name:<16} {on_calendar(job):<28} last due {previous_run(job, now):%Y-%m-%dT%H:%MZ}  '
                  f'last success {iso(satisfied) if satisfied else "none"}  '
                  f'{"OVERDUE" if self.overdue(job) else "ok"}  '
                  f'refused since boot {state["refusals"].get(job.name, 0)}')
        return 0

    # ==================== METRICS ====================

    def metrics(self, state):
        unlocked = self.unlocked(state)
        lines = [
            '# HELP hookrelay_host_unlocked 1 once deploy/bin/deploy.sh succeeded in this boot with rendered secrets, 0 while the host is locked.',
            '# TYPE hookrelay_host_unlocked gauge',
            f'hookrelay_host_unlocked {1 if unlocked else 0}',
            '# HELP hookrelay_host_boot_time_seconds Unix time of the last boot of the host.',
            '# TYPE hookrelay_host_boot_time_seconds gauge',
            f'hookrelay_host_boot_time_seconds {state["boot_time"]}',
            '# HELP hookrelay_host_last_unlock_timestamp_seconds Unix time of the last unlock in this boot, 0 while the host is locked.',
            '# TYPE hookrelay_host_last_unlock_timestamp_seconds gauge',
            f'hookrelay_host_last_unlock_timestamp_seconds {state["unlocked_at"] if unlocked else 0}',
            '# HELP hookrelay_host_task_refusals_total Scheduled jobs refused because the host was locked, since the last boot.',
            '# TYPE hookrelay_host_task_refusals_total counter',
        ]
        lines += [f'hookrelay_host_task_refusals_total{{task="{name}"}} {state["refusals"].get(name, 0)}'
                  for name in JOB_NAMES]
        lines += ['# HELP hookrelay_host_task_last_success_timestamp_seconds Unix time of the last success of a scheduled job, 0 when none is recorded.',
                  '# TYPE hookrelay_host_task_last_success_timestamp_seconds gauge']
        lines += [f'hookrelay_host_task_last_success_timestamp_seconds{{task="{name}"}} {self.last_success(name) or 0}'
                  for name in JOB_NAMES]
        if state.get('storage_checked_at') is not None:
            lines += ['# HELP hookrelay_host_secret_storage_ok 1 when the last check-secret-storage.py run of this boot accepted the storage, 0 when it refused.',
                      '# TYPE hookrelay_host_secret_storage_ok gauge',
                      f'hookrelay_host_secret_storage_ok {1 if state.get("storage_ok") else 0}',
                      '# HELP hookrelay_host_secret_storage_checked_timestamp_seconds Unix time of the last storage check of this boot.',
                      '# TYPE hookrelay_host_secret_storage_checked_timestamp_seconds gauge',
                      f'hookrelay_host_secret_storage_checked_timestamp_seconds {state["storage_checked_at"]}']
        return '\n'.join(lines) + '\n'


def iso(stamp):
    return datetime.fromtimestamp(stamp, tz=timezone.utc).strftime('%Y-%m-%dT%H:%M:%SZ')


def main(argv=None, host=None):
    parser = argparse.ArgumentParser(description=__doc__.split('\n', 1)[0])
    parser.add_argument('--state-dir', default=str(STATE_DIR))
    parser.add_argument('--stamp-dir', default=str(STAMP_DIR))
    parser.add_argument('--checkout', default=str(CHECKOUT))
    parser.add_argument('--env-file', default=os.environ.get('HOOKRELAY_ENV_FILE') or None)
    commands = parser.add_subparsers(dest='command', required=True)
    for name in ('boot', 'mark-unlocked', 'lock', 'run-overdue', 'status', 'check-storage'):
        commands.add_parser(name)
    commands.add_parser('require-unlocked').add_argument('job', choices=JOB_NAMES)
    run = commands.add_parser('run')
    run.add_argument('--if-overdue', action='store_true')
    run.add_argument('job', choices=JOB_NAMES)
    arguments = parser.parse_args(argv)
    if host is None:
        host = Host(arguments.state_dir, arguments.stamp_dir, arguments.checkout, env_file=arguments.env_file)
    else:  # an injected host (scripts/test_host_state.py): this call's selection only
        host.selected_env_file = Path(arguments.env_file).absolute() if arguments.env_file else None
    if arguments.command == 'boot':
        return host.boot()
    if arguments.command == 'mark-unlocked':
        return host.mark_unlocked()
    if arguments.command == 'lock':
        return host.lock()
    if arguments.command == 'require-unlocked':
        return host.require_unlocked(arguments.job)
    if arguments.command == 'run':
        return host.run(arguments.job, only_if_overdue=arguments.if_overdue)
    if arguments.command == 'run-overdue':
        return host.run_overdue()
    if arguments.command == 'check-storage':
        return host.check_storage()
    return host.status()


if __name__ == '__main__':
    sys.exit(main())
