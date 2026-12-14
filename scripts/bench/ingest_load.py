#!/usr/bin/env python3
"""Open-loop ingest load generator for POST /v1/events (remediation step R5.4, benchmark B3; game
day defects R9.2-D7 and R9.2-D8).

Sends events at a fixed offered rate for a fixed duration. The loop is open: request i is
scheduled at start + i / rate whatever the server does, so a slow server shows up as latency and
not as a lower offered rate. Each worker thread owns one keep-alive http.client connection.
Latency is measured from a request's scheduled time, so waiting for a free connection counts
(no coordinated omission); the service time from the actual send is reported as well.

Non-2xx responses are counted per status and never raised; connection failures and timeouts are
counted as errors by exception type and by class (connect_timeout, read_timeout,
connection_refused, connection_reset, tls, dns, other). The report records the environment
fingerprint (CPU, memory, operating system, Python, Docker engine, commit) and never contains the
API key.

Per-request record (R9.2-D7). Every request is appended to a JSON Lines sidecar (--requests-out;
by default the report's path with the suffix .requests.jsonl) and flushed at once, so the records
written before a kill survive it (the requests still in flight then, at most --concurrency, have
none, although the server may have accepted them). One record holds seq (a sequence number, monotonic in
schedule order over the whole process), run, tenant (--tenant), scheduledAt and startedAt (UTC,
millisecond precision), durationMs (from the start of the request, connecting included, to its
end), status (the HTTP status, or null), errorClass and error (the exception's type and the
operating system's or TLS library's fixed reason text: never the key, a header value, a body or
bytes a peer sent). The summary report is rewritten atomically every CHECKPOINT_SECONDS while the
generator runs (status "running") and at the end ("complete", "stopped" after --fail-fast,
"interrupted" after SIGTERM or SIGINT, "failed" after an internal error).

--fail-fast stops scheduling at the first response other than 202 or the first request error,
prints one line with that request's sequence number, start time and class, lets the requests
already in flight finish (they are recorded too) and exits with status 3. SIGTERM and SIGINT stop
the generator the same way and exit with 128 plus the signal number.

Bounded memory (R9.2-D8). Nothing per request is kept in memory: a run holds counters, the
scheduled requests not yet sent (at most PENDING_PER_WORKER per worker; a slower server shows as
send delay) and four latency sketches, and all workers share one TLS context. A sketch keeps the
exact count, minimum, maximum and mean, and counts values in logarithmic buckets whose
representative lies within SKETCH_RELATIVE_ACCURACY (0.1 %) of every value in its bucket
(DDSketch's construction), so its nearest-rank percentile is within 0.1 % of the exact one (the
report rounds to 0.001 ms); values at or below SKETCH_LOW_MS are counted together and reported as
0 ms, clamped to the exact minimum and maximum.

Use it only against a disposable stack (docs/capacity/README.md), never against a shared or
production deployment. Plain http:// is accepted only for a loopback host (localhost, 127.0.0.0/8,
::1), the documented Compose stack: every request carries X-Api-Key, so a remote target must be
https:// (certificate and host name verified). Standard library only (Python 3.11+).

Example:
  python3 scripts/bench/ingest_load.py --base http://127.0.0.1:8080 \\
      --key-env HOOKRELAY_DEV_API_KEY --rate 100 --duration 60 \\
      --out backend/build/reports/bench/ingest.json
"""
import argparse
import http.client
import ipaddress
import json
import math
import os
import platform
import queue
import re
import signal
import socket
import ssl
import subprocess
import sys
import threading
import time
import traceback
import uuid
from dataclasses import dataclass
from datetime import datetime, timezone
from fractions import Fraction
from pathlib import Path
from urllib.parse import urlsplit

SCHEMA_VERSION = 2
EVENTS_PATH = '/v1/events'
REPO_ROOT = Path(__file__).resolve().parents[2]
COMMAND_TIMEOUT_SECONDS = 20
START_LEAD_SECONDS = 0.05
# The only answer --fail-fast accepts: POST /v1/events answers 202 Accepted (docs/openapi.yaml).
ACCEPTED_STATUS = 202
# How often the summary report is rewritten while the generator runs.
CHECKPOINT_SECONDS = 10.0
# Scheduled requests a worker may have waiting; beyond it the scheduler waits (send delay grows).
PENDING_PER_WORKER = 4
QUEUE_POLL_SECONDS = 0.1
SKETCH_RELATIVE_ACCURACY = 0.001
SKETCH_LOW_MS = 0.001
MAX_ERROR_MESSAGE = 160
EXIT_STOPPED = 3
TENANT_LABEL = re.compile(r'[A-Za-z0-9._-]{1,32}')
# What an API key may hold: visible ASCII, which an HTTP header value carries unchanged.
HEADER_TOKEN = re.compile(r'[!-~]+')
ERROR_CLASSES = ('connect_timeout', 'read_timeout', 'connection_refused', 'connection_reset',
                 'tls', 'dns', 'other')
REQUESTS_SUFFIX = '.requests.jsonl'


# ==================== STATISTICS ====================

def nearest_rank_position(percentile, count):
    """The 1-based nearest rank ceil(p / 100 * n), in exact decimal arithmetic."""
    if not 0 < percentile <= 100:
        raise ValueError('percentile must be greater than 0 and at most 100')
    # 95 * 20 / 100 must be rank 19, not 20 after a rounding error.
    return max(1, math.ceil(Fraction(str(percentile)) * count / 100))


def nearest_rank(samples, percentile):
    """The nearest-rank percentile: the sample at rank ceil(p / 100 * n) of the ascending order."""
    if not samples:
        raise ValueError('at least one sample is required')
    ordered = sorted(samples)
    return ordered[nearest_rank_position(percentile, len(ordered)) - 1]


def median(values):
    ordered = sorted(values)
    if not ordered:
        raise ValueError('at least one value is required')
    middle = len(ordered) // 2
    if len(ordered) % 2:
        return ordered[middle]
    return (ordered[middle - 1] + ordered[middle]) / 2


class LatencySketch:
    """A bounded-memory distribution of durations in milliseconds (R9.2-D8; see the module comment).

    Bucket k holds the values in (gamma^(k-1), gamma^k], gamma = (1 + a) / (1 - a); its
    representative 2 * gamma^k / (gamma + 1) is within the relative accuracy a of each of them. The
    number of buckets depends on the range of the values, not on how many there are: from 1 us to
    3 hours at most about 12,000, in practice a few hundred. Not thread-safe; RunStats locks it.
    """

    def __init__(self, relative_accuracy=SKETCH_RELATIVE_ACCURACY):
        self._gamma = (1 + relative_accuracy) / (1 - relative_accuracy)
        self._log_gamma = math.log(self._gamma)
        self._buckets = {}
        self._low = 0
        self.count = 0
        self._total = 0.0
        self._minimum = math.inf
        self._maximum = -math.inf

    def add(self, value):
        self.count += 1
        self._total += value
        self._minimum = min(self._minimum, value)
        self._maximum = max(self._maximum, value)
        if value <= SKETCH_LOW_MS:
            self._low += 1
        else:
            index = math.ceil(math.log(value) / self._log_gamma)
            self._buckets[index] = self._buckets.get(index, 0) + 1

    def percentile(self, percentile):
        """The nearest-rank percentile, within the relative accuracy of the exact one."""
        if not self.count:
            raise ValueError('at least one sample is required')
        rank = nearest_rank_position(percentile, self.count)
        if rank == self.count:
            return self._maximum  # exact, like the minimum below
        if rank == 1:
            return self._minimum
        estimate, seen = 0.0, self._low
        if rank > seen:
            for index in sorted(self._buckets):
                seen += self._buckets[index]
                if seen >= rank:
                    estimate = 2 * self._gamma ** index / (self._gamma + 1)
                    break
        return min(max(estimate, self._minimum), self._maximum)

    def summary(self):
        """Count, extremes, mean and p50/p95/p99, or None without samples."""
        if not self.count:
            return None
        return {
            'count': self.count,
            'min': round(self._minimum, 3),
            'p50': round(self.percentile(50), 3),
            'p95': round(self.percentile(95), 3),
            'p99': round(self.percentile(99), 3),
            'max': round(self._maximum, 3),
            'mean': round(self._total / self.count, 3),
        }


# ==================== REQUESTS ====================

def event_body(event_type, payload_bytes, sequence):
    """An event whose `data` object serialises to exactly payload_bytes bytes (when that is at
    least the size of {"sequence":n,"padding":""})."""
    data = {'sequence': sequence, 'padding': ''}
    base = len(json.dumps(data, separators=(',', ':')))
    data['padding'] = 'x' * max(0, payload_bytes - base)
    return json.dumps({'eventType': event_type, 'data': data}, separators=(',', ':')).encode()


def is_loopback(host):
    """Whether `host` is literally loopback: `localhost` or a loopback IP address. Names are not
    resolved, so a name that merely resolves to a loopback address does not count."""
    if host.lower() == 'localhost':
        return True
    try:
        return ipaddress.ip_address(host).is_loopback
    except ValueError:
        return False


@dataclass(frozen=True)
class Target:
    scheme: str
    host: str
    port: int
    path_prefix: str

    @staticmethod
    def parse(base):
        parts = urlsplit(base)
        if parts.scheme not in ('http', 'https') or not parts.hostname:
            raise ValueError('--base must be an http:// or https:// URL with a host')
        if parts.query or parts.fragment:
            raise ValueError('--base must not carry a query or fragment')
        if parts.scheme == 'http' and not is_loopback(parts.hostname):
            # Every request carries the API key: never send it in cleartext off this machine.
            raise ValueError('--base must be https:// unless the host is loopback '
                             '(localhost, 127.0.0.0/8 or ::1)')
        port = parts.port or (443 if parts.scheme == 'https' else 80)
        return Target(parts.scheme, parts.hostname, port, parts.path.rstrip('/'))

    def label(self):
        """scheme://host:port only: never user information, paths or keys."""
        return f'{self.scheme}://{self.host}:{self.port}'

    def tls_context(self):
        """The platform's default trust store, certificate and host name verified (explicit, so no
        interpreter-wide default can turn verification off for the API key's sake); None for
        http. One context serves every connection of a run: each one loads the whole trust store."""
        return ssl.create_default_context() if self.scheme == 'https' else None

    def connect(self, timeout, context=None):
        """A connection that is not open yet (Sender opens it, so a failure has its phase)."""
        if self.scheme == 'https':
            return http.client.HTTPSConnection(self.host, self.port, timeout=timeout,
                                               context=context or self.tls_context())
        return http.client.HTTPConnection(self.host, self.port, timeout=timeout)


def classify_failure(failure, phase):
    """The error class of a request failure; `phase` is 'connect' (TCP connect and TLS handshake)
    or 'exchange' (sending the request and reading the response)."""
    if isinstance(failure, socket.gaierror):
        return 'dns'
    if isinstance(failure, ssl.SSLError):
        return 'tls'
    if isinstance(failure, TimeoutError):
        return 'connect_timeout' if phase == 'connect' else 'read_timeout'
    if isinstance(failure, ConnectionRefusedError):
        return 'connection_refused'
    # http.client.RemoteDisconnected (a kept-alive connection the peer closed) is a reset too.
    if isinstance(failure, (ConnectionResetError, ConnectionAbortedError, BrokenPipeError)):
        return 'connection_reset'
    return 'other'


def failure_message(failure):
    """A short message: the exception's type and a reason from a fixed vocabulary (the operating
    system's strerror, OpenSSL's reason or verification message, http.client's fixed text).
    str(failure) is never used: some exceptions carry bytes the peer sent (BadStatusLine)."""
    if isinstance(failure, ssl.SSLCertVerificationError):
        detail = failure.verify_message
    elif isinstance(failure, ssl.SSLError):
        detail = failure.reason
    elif isinstance(failure, http.client.RemoteDisconnected):
        detail = 'remote end closed connection without response'
    elif isinstance(failure, TimeoutError) and failure.errno is None:
        detail = 'timed out'
    elif isinstance(failure, OSError):
        detail = failure.strerror
    else:
        detail = None
    name = type(failure).__name__
    return (f'{name}: {detail}' if detail else name)[:MAX_ERROR_MESSAGE]


@dataclass(frozen=True, slots=True)
class Outcome:
    sequence: int
    scheduled: float        # clock seconds
    started: float          # actual start of the request (connecting included)
    completed: float
    status: object          # HTTP status code, or None when no response arrived
    error: object           # exception type name, or None
    error_class: object     # one of ERROR_CLASSES, or None
    message: object         # failure_message(), or None

    @property
    def latency_ms(self):
        """Completion minus scheduled time."""
        return (self.completed - self.scheduled) * 1000

    @property
    def service_ms(self):
        """Completion minus actual start."""
        return (self.completed - self.started) * 1000

    @property
    def send_delay_ms(self):
        """Actual start minus scheduled time (generator saturation)."""
        return (self.started - self.scheduled) * 1000


class Sender:
    """Sends one request per call on the calling thread's own keep-alive connection."""

    def __init__(self, target, api_key, event_type, payload_bytes, idempotency, timeout, clock):
        self.target = target
        self.api_key = api_key
        self.event_type = event_type
        self.payload_bytes = payload_bytes
        self.idempotency = idempotency
        self.timeout = timeout
        self.clock = clock
        self.context = target.tls_context()
        self.run_id = uuid.uuid4().hex
        self.local = threading.local()
        self.lock = threading.Lock()
        self.connections = set()  # the open ones only: a failed connection is dropped

    def send(self, sequence, scheduled):
        body = event_body(self.event_type, self.payload_bytes, sequence)
        headers = {'Content-Type': 'application/json', 'X-Api-Key': self.api_key}
        if self.idempotency == 'unique':
            headers['Idempotency-Key'] = f'bench-{self.run_id}-{sequence}'
        connection = getattr(self.local, 'connection', None)
        if connection is None:
            connection = self.target.connect(self.timeout, self.context)
            self.local.connection = connection
            with self.lock:
                self.connections.add(connection)
        started = self.clock()
        phase = 'connect'
        try:
            if connection.sock is None:  # new, or closed by the server after its last response
                connection.connect()
            phase = 'exchange'
            connection.request('POST', self.target.path_prefix + EVENTS_PATH, body=body,
                               headers=headers)
            response = connection.getresponse()
            response.read()
            done = self.clock()
            return Outcome(sequence, scheduled, started, done, response.status, None, None, None)
        except (OSError, http.client.HTTPException) as failure:
            # Includes refused connections, resets and socket timeouts; the next request of this
            # thread reconnects. Counted, never raised.
            done = self.clock()
            connection.close()
            self.local.connection = None
            with self.lock:
                self.connections.discard(connection)
            return Outcome(sequence, scheduled, started, done, None, type(failure).__name__,
                           classify_failure(failure, phase), failure_message(failure))

    def close(self):
        with self.lock:
            for connection in self.connections:
                connection.close()
            self.connections.clear()


# ==================== RECORDING ====================

class Timeline:
    """Maps the run clock (monotonic seconds) to UTC: one anchor, taken once."""

    def __init__(self, clock=time.perf_counter, wall=time.time):
        self.clock = clock
        self._anchor_wall = wall()
        self._anchor_clock = clock()

    def utc(self, instant):
        """ISO 8601 UTC with millisecond precision, for example 2026-12-13T20:41:14.123Z."""
        moment = datetime.fromtimestamp(self._anchor_wall + (instant - self._anchor_clock),
                                        timezone.utc)
        return moment.isoformat(timespec='milliseconds').replace('+00:00', 'Z')

    def now(self):
        return self.utc(self.clock())


class Stop:
    """A request to stop scheduling; the first request wins and is kept as the reason."""

    def __init__(self):
        self._event = threading.Event()
        # Reentrant: a second signal can arrive while the main thread's handler holds it
        self._lock = threading.RLock()
        self.reason = None

    def request(self, reason):
        """Records `reason` (a dict) and sets the stop; False if a stop was already requested."""
        with self._lock:
            if self.reason is not None:
                return False
            self.reason = reason
            self._event.set()
            return True

    def is_set(self):
        return self._event.is_set()

    def wait(self, timeout):
        return self._event.wait(timeout)


class RequestLog:
    """The per-request JSON Lines sidecar (R9.2-D7): one record per request, flushed at once.
    Not thread-safe; Recorder serialises the writes."""

    def __init__(self, path):
        self.path = path
        self._handle = open(path, 'w', encoding='utf-8')

    def write(self, record):
        self._handle.write(json.dumps(record, separators=(',', ':')) + '\n')
        self._handle.flush()

    def close(self):
        self._handle.flush()
        os.fsync(self._handle.fileno())
        self._handle.close()


class RunStats:
    """Counters and sketches of one run. Nothing per request is retained. Not thread-safe on its
    own: Recorder and the scheduler lock it through `lock`."""

    def __init__(self, planned, rate):
        self.lock = threading.Lock()
        self.planned = planned
        self.rate = rate
        self.run_id = None
        self.first_sequence = None
        self.scheduled = 0
        self.skipped = 0
        self.statuses = {}
        self.errors = {}
        self.error_classes = {}
        self.accepted = 0
        self.latency = LatencySketch()
        self.accepted_latency = LatencySketch()
        self.service = LatencySketch()
        self.send_delay = LatencySketch()
        self.start = None
        self.last_scheduled = None
        self.last_completed = None

    def add(self, outcome):
        self.send_delay.add(outcome.send_delay_ms)
        if self.last_completed is None or outcome.completed > self.last_completed:
            self.last_completed = outcome.completed
        if outcome.status is None:
            self.errors[outcome.error] = self.errors.get(outcome.error, 0) + 1
            self.error_classes[outcome.error_class] = self.error_classes.get(outcome.error_class,
                                                                             0) + 1
            return
        key = str(outcome.status)
        self.statuses[key] = self.statuses.get(key, 0) + 1
        self.latency.add(outcome.latency_ms)
        self.service.add(outcome.service_ms)
        if 200 <= outcome.status < 300:
            self.accepted += 1
            self.accepted_latency.add(outcome.latency_ms)

    def summary(self):
        """The run's summary (the report's `runs` entry, without index and warmup)."""
        with self.lock:
            answered = sum(self.statuses.values())
            errors = sum(self.errors.values())
            start = self.start if self.start is not None else 0.0
            finished = self.last_completed if self.last_completed is not None else start
            elapsed = max(finished - start, 1e-9)
            # Sending spans scheduled - 1 intervals; add one so a perfect pacer reports `rate`.
            span = max((self.last_scheduled or start) - start, 0) + 1 / self.rate
            return {
                'runId': self.run_id,
                'firstSequence': self.first_sequence,
                'planned': self.planned,
                'requests': answered + errors,
                'notSent': self.skipped,
                'answered': answered,
                'accepted': self.accepted,
                'errorCount': errors,
                'errors': dict(sorted(self.errors.items())),
                'errorClasses': dict(sorted(self.error_classes.items())),
                'statusHistogram': dict(sorted(self.statuses.items())),
                'serverErrors': sum(c for s, c in self.statuses.items() if s.startswith('5')),
                'rateLimited': self.statuses.get('429', 0),
                'elapsedSeconds': round(elapsed, 3),
                'achievedSendRate': round(self.scheduled / span, 3) if self.scheduled else 0.0,
                'achievedRate': round(answered / elapsed, 3),
                'acceptedRate': round(self.accepted / elapsed, 3),
                'latencyMs': self.latency.summary(),
                'acceptedLatencyMs': self.accepted_latency.summary(),
                'serviceTimeMs': self.service.summary(),
                'sendDelayMs': self.send_delay.summary(),
            }


class Recorder:
    """Receives every outcome on the worker threads: the run's statistics, the request record and
    the --fail-fast decision, under the run's lock, so that the records, the counters and the stop
    agree. The API key is redacted from every message (defence in depth: none carries it)."""

    def __init__(self, stats, stop, log=None, fail_fast=False, tenant=None, run_index=0,
                 timeline=None, secret=None, out=None):
        self.stats = stats
        self.stop = stop
        self.log = log
        self.fail_fast = fail_fast
        self.tenant = tenant
        self.run_index = run_index
        self.timeline = timeline or Timeline()
        self.secret = secret
        self.out = out

    def record(self, outcome):
        message = outcome.message
        if message and self.secret and self.secret in message:
            message = message.replace(self.secret, '[redacted]')
        with self.stats.lock:
            self.stats.add(outcome)
            started_at = self.timeline.utc(outcome.started)
            if self.log is not None:
                self.log.write({
                    'seq': outcome.sequence,
                    'run': self.run_index,
                    'tenant': self.tenant,
                    'scheduledAt': self.timeline.utc(outcome.scheduled),
                    'startedAt': started_at,
                    'durationMs': round(outcome.service_ms, 3),
                    'status': outcome.status,
                    'errorClass': outcome.error_class,
                    'error': message,
                })
            if self.fail_fast and outcome.status != ACCEPTED_STATUS:
                disposition = (f'http_{outcome.status}' if outcome.status is not None
                               else outcome.error_class)
                if self.stop.request({'reason': 'fail-fast', 'seq': outcome.sequence,
                                      'run': self.run_index, 'startedAt': started_at,
                                      'class': disposition, 'status': outcome.status}):
                    print(f'ingest_load: STOP (--fail-fast) seq={outcome.sequence} '
                          f'startedAt={started_at} class={disposition} '
                          f'tenant={self.tenant or "-"}', file=self.out or sys.stderr, flush=True)


def planned_requests(rate, duration):
    return int(rate * duration)


def run_load(target, api_key, rate, duration, concurrency, payload_bytes, idempotency,
             timeout, event_type, clock=time.perf_counter, *, recorder=None, stop=None,
             first_sequence=0):
    """One open-loop run: floor(rate * duration) requests scheduled 1 / rate apart, fewer when
    `stop` is set (the requests still waiting are then not sent). Returns the run's summary."""
    total = planned_requests(rate, duration)
    stop = stop or Stop()
    recorder = recorder or Recorder(RunStats(total, rate), stop)
    stats = recorder.stats
    sender = Sender(target, api_key, event_type, payload_bytes, idempotency, timeout, clock)
    pending = queue.Queue(maxsize=concurrency * PENDING_PER_WORKER)
    failures = []

    def work():
        try:
            while (item := pending.get()) is not None:
                if stop.is_set():
                    with stats.lock:
                        stats.skipped += 1
                    continue
                recorder.record(sender.send(*item))
        except BaseException as failure:  # the worker's boundary: stop the run, re-raised below
            failures.append(failure)
            stop.request({'reason': 'internal error', 'error': type(failure).__name__})

    workers = [threading.Thread(target=work, name=f'ingest-{n}', daemon=True)
               for n in range(concurrency)]
    with stats.lock:
        stats.run_id, stats.first_sequence = sender.run_id, first_sequence
        stats.start = start = clock() + START_LEAD_SECONDS
    for worker in workers:
        worker.start()
    try:
        for index in range(total):
            scheduled = start + index / rate
            wait = scheduled - clock()
            # Open-loop pacing, interruptible by a stop (the purpose of the generator).
            if stop.is_set() or (wait > 0 and stop.wait(wait)):
                break
            if not _offer(pending, (first_sequence + index, scheduled), stop):
                break
            with stats.lock:
                stats.scheduled += 1
                stats.last_scheduled = clock()
    finally:
        for _ in workers:
            _offer(pending, None, None, workers)
        for worker in workers:
            worker.join()
        sender.close()
    if failures:
        raise failures[0]
    return stats.summary()


def _offer(pending, item, stop, workers=None):
    """Puts `item` on the bounded queue, waiting while it is full; False if `stop` was set first,
    or (for the end markers) once no worker is left to take it."""
    while True:
        if stop is not None and stop.is_set():
            return False
        if workers is not None and not any(worker.is_alive() for worker in workers):
            return False
        try:
            pending.put(item, timeout=QUEUE_POLL_SECONDS)
            return True
        except queue.Full:
            continue


# ==================== ENVIRONMENT FINGERPRINT ====================

def _command(*arguments):
    try:
        completed = subprocess.run(arguments, capture_output=True, text=True,
                                   timeout=COMMAND_TIMEOUT_SECONDS, check=False)
    except (OSError, subprocess.SubprocessError):
        return None
    return completed.stdout.strip() if completed.returncode == 0 else None


def _proc_field(path, name):
    try:
        for line in Path(path).read_text(encoding='utf-8').splitlines():
            if line.startswith(name):
                return line.split(':', 1)[1].strip()
    except OSError:
        return None
    return None


def environment():
    """Where the numbers were measured. Unknown values are 'unavailable', never guessed."""
    system = platform.system()
    if system == 'Darwin':
        cpu_model = _command('sysctl', '-n', 'machdep.cpu.brand_string')
        memory = _command('sysctl', '-n', 'hw.memsize')
        memory_bytes = int(memory) if memory and memory.isdigit() else None
    else:
        cpu_model = _proc_field('/proc/cpuinfo', 'model name') or platform.processor() or None
        total = _proc_field('/proc/meminfo', 'MemTotal')
        digits = ''.join(ch for ch in total or '' if ch.isdigit())
        memory_bytes = int(digits) * 1024 if digits else None
    sha = (_command('git', '-C', str(REPO_ROOT), 'rev-parse', 'HEAD')
           or os.environ.get('GITHUB_SHA'))
    status = _command('git', '-C', str(REPO_ROOT), 'status', '--porcelain', '--untracked-files=no')
    docker_format = ('{{.ServerVersion}}|{{.NCPU}}|{{.MemTotal}}|{{.OperatingSystem}}'
                     '|{{.Architecture}}|{{.KernelVersion}}')
    docker_fields = (_command('docker', 'info', '--format', docker_format) or '').split('|')
    docker = ({'serverVersion': 'unavailable'} if len(docker_fields) != 6 else dict(zip(
        ('serverVersion', 'cpus', 'memoryBytes', 'operatingSystem', 'architecture',
         'kernelVersion'), docker_fields)))
    return {
        'capturedAt': datetime.now(timezone.utc).isoformat(),
        'commit': {
            'sha': sha or 'unavailable',
            'sha7': (sha or '')[:7],
            'trackedChanges': ('unavailable' if status is None
                               else 'none' if not status else 'uncommitted changes present'),
        },
        'cpu': {'model': cpu_model or 'unavailable', 'logicalCores': os.cpu_count(),
                'architecture': platform.machine()},
        'memoryBytes': memory_bytes if memory_bytes is not None else 'unavailable',
        'os': {'name': system, 'release': platform.release(), 'platform': platform.platform()},
        'python': platform.python_version(),
        'docker': docker,
        'ci': {'githubActions': 'GITHUB_ACTIONS' in os.environ,
               'runnerOs': os.environ.get('RUNNER_OS', 'none')},
    }


# ==================== REPORT ====================

LATENCY_METHOD = ('nearest rank of a logarithmic sketch: within 0.1 % of the exact nearest-rank '
                  'sample (0 ms for values up to 0.001 ms); count, min, max and mean exact')


def build_report(configuration, runs, fingerprint, started_at, status='complete', stop=None,
                 updated_at=None):
    measured = [run for run in runs if not run['warmup']]
    answered = [run for run in measured if run['latencyMs'] is not None]
    histogram, classes = {}, {}
    for run in measured:
        for status_code, count in run['statusHistogram'].items():
            histogram[status_code] = histogram.get(status_code, 0) + count
        for name, count in run.get('errorClasses', {}).items():
            classes[name] = classes.get(name, 0) + count
    updated_at = updated_at or datetime.now(timezone.utc).isoformat()
    return {
        'schemaVersion': SCHEMA_VERSION,
        'benchmark': 'ingest',
        'tool': 'scripts/bench/ingest_load.py',
        'description': 'B3: open-loop POST /v1/events at a fixed offered rate',
        'configuration': configuration,
        'status': status,
        'stop': stop,
        'metric': 'achievedRate',
        'unit': 'responses/s',
        'median': round(median([run['achievedRate'] for run in measured]), 3) if measured else None,
        'medianAcceptedRate': (round(median([run['acceptedRate'] for run in measured]), 3)
                               if measured else None),
        'p50': round(median([run['latencyMs']['p50'] for run in answered]), 3) if answered else None,
        'p95': round(median([run['latencyMs']['p95'] for run in answered]), 3) if answered else None,
        'p99': round(median([run['latencyMs']['p99'] for run in answered]), 3) if answered else None,
        'latencyUnit': 'ms (median over measured runs of each run nearest-rank percentile)',
        'latencyMethod': LATENCY_METHOD,
        'statusHistogram': dict(sorted(histogram.items())),
        'errorCount': sum(run['errorCount'] for run in measured),
        'errorClasses': dict(sorted(classes.items())),
        'serverErrors': sum(run['serverErrors'] for run in measured),
        'runs': runs,
        'startedAt': started_at,
        'updatedAt': updated_at,
        'finishedAt': None if status == 'running' else updated_at,
        'environment': fingerprint,
    }


class Session:
    """The report of a whole invocation: written at the start, every CHECKPOINT_SECONDS from a
    daemon thread and at the end, each time atomically (a temporary file renamed over the report),
    so that a killed generator leaves its last checkpoint."""

    def __init__(self, path, configuration, fingerprint, started_at, interval=None):
        self.path = path
        self.configuration = configuration
        self.fingerprint = fingerprint
        self.started_at = started_at
        self.interval = CHECKPOINT_SECONDS if interval is None else interval
        self.runs = []
        self.current = None
        self._lock = threading.Lock()
        self._done = threading.Event()
        self._thread = threading.Thread(target=self._checkpoints, name='ingest-report',
                                        daemon=True)

    def start(self):
        self.write('running')
        self._thread.start()

    def begin_run(self, index, warmup, stats):
        with self._lock:
            self.current = (index, warmup, stats)

    def end_run(self, index, warmup, summary):
        with self._lock:
            self.runs.append({'index': index, 'warmup': warmup, **summary})
            self.current = None

    def finish(self, status, stop):
        self._done.set()
        if self._thread.is_alive():
            self._thread.join()
        return self.write(status, stop)

    def write(self, status, stop=None):
        with self._lock:
            runs = list(self.runs)
            if self.current is not None:
                index, warmup, stats = self.current
                runs.append({'index': index, 'warmup': warmup, **stats.summary()})
            report = build_report(self.configuration, runs, self.fingerprint, self.started_at,
                                  status, stop)
            partial = self.path.with_name(self.path.name + '.tmp')
            partial.write_text(json.dumps(report, indent=2) + '\n', encoding='utf-8')
            os.replace(partial, self.path)
            return report

    def _checkpoints(self):
        while not self._done.wait(self.interval):
            self.write('running')


def parse_arguments(argv):
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument('--base', required=True, help='backend base URL, e.g. http://127.0.0.1:8080')
    keys = parser.add_mutually_exclusive_group(required=True)
    keys.add_argument('--key', help='API key (visible in the process list; prefer --key-env)')
    keys.add_argument('--key-env', metavar='NAME', help='read the API key from this environment variable')
    parser.add_argument('--rate', type=float, required=True, help='offered requests per second')
    parser.add_argument('--duration', type=float, required=True, help='seconds per measured run')
    parser.add_argument('--concurrency', type=int, default=32,
                        help='worker threads, each with one keep-alive connection (default 32)')
    parser.add_argument('--payload-bytes', type=int, default=1024,
                        help='serialised size of the event data object (default 1024)')
    parser.add_argument('--idempotency', choices=('none', 'unique'), default='unique',
                        help='send a unique Idempotency-Key per request or none (default unique)')
    parser.add_argument('--timeout', type=float, default=10.0, help='socket timeout in seconds')
    parser.add_argument('--event-type', default='bench.ingest')
    parser.add_argument('--warmup', type=float, default=0.0,
                        help='seconds of discarded warm-up at the same rate before the runs')
    parser.add_argument('--runs', type=int, default=1, help='measured runs; the median is reported')
    parser.add_argument('--out', type=Path, required=True, help='JSON report path')
    parser.add_argument('--requests-out', type=Path,
                        help=f'per-request JSON Lines path (default: --out with {REQUESTS_SUFFIX})')
    parser.add_argument('--tenant', help='label written into every request record, such as the '
                                         'tenant a or b: 1 to 32 of A-Z a-z 0-9 . _ -')
    parser.add_argument('--fail-fast', action='store_true',
                        help=f'stop at the first response other than {ACCEPTED_STATUS} or the first '
                             f'request error and exit with status {EXIT_STOPPED}')
    args = parser.parse_args(argv)
    if args.rate <= 0 or args.duration <= 0 or args.concurrency < 1 or args.runs < 1 \
            or args.warmup < 0 or args.payload_bytes < 0 or args.timeout <= 0:
        parser.error('rate, duration, timeout and runs must be positive; concurrency at least 1')
    if args.tenant is not None and not TENANT_LABEL.fullmatch(args.tenant):
        parser.error('--tenant must be 1 to 32 characters of A-Z, a-z, 0-9, ".", "_" or "-"')
    args.requests_out = args.requests_out or requests_path(args.out)
    if args.requests_out.resolve() == args.out.resolve():
        parser.error('--requests-out must differ from --out')
    return args


def requests_path(out):
    """The default sidecar: gen-gd1-a.json -> gen-gd1-a.requests.jsonl."""
    stem = out.name[:-len('.json')] if out.name.endswith('.json') else out.name
    return out.with_name(stem + REQUESTS_SUFFIX)


def main(argv=None):
    args = parse_arguments(argv)
    api_key = args.key if args.key is not None else os.environ.get(args.key_env, '')
    if not api_key:
        print('ingest_load: no API key (empty --key or unset --key-env variable)', file=sys.stderr)
        return 2
    if not HEADER_TOKEN.fullmatch(api_key):
        # http.client would refuse the header with an exception that quotes the key
        print('ingest_load: the API key holds whitespace or a control character, which a header '
              'cannot carry (the key is not printed)', file=sys.stderr)
        return 2
    try:
        target = Target.parse(args.base)
    except ValueError as invalid:
        print(f'ingest_load: {invalid}', file=sys.stderr)
        return 2
    configuration = {
        'target': target.label(),
        'endpoint': EVENTS_PATH,
        'rate': args.rate,
        'durationSeconds': args.duration,
        'concurrency': args.concurrency,
        'payloadBytes': args.payload_bytes,
        'idempotency': args.idempotency,
        'timeoutSeconds': args.timeout,
        'eventType': args.event_type,
        'warmupSeconds': args.warmup,
        'runs': args.runs,
        'tenant': args.tenant,
        'failFast': args.fail_fast,
        'requestsFile': args.requests_out.name,
    }
    plan = ([('warmup', args.warmup)] if args.warmup > 0 else []) + \
        [('run', args.duration)] * args.runs
    for path in (args.out, args.requests_out):
        path.parent.mkdir(parents=True, exist_ok=True)
    stop, timeline = Stop(), Timeline()
    session = Session(args.out, configuration, environment(),
                      datetime.now(timezone.utc).isoformat())

    def drive(log):
        sequence = 0
        for index, (kind, seconds) in enumerate(plan):
            if stop.is_set():
                return
            stats = RunStats(planned_requests(args.rate, seconds), args.rate)
            recorder = Recorder(stats, stop, log, args.fail_fast, args.tenant, index, timeline,
                                api_key)
            session.begin_run(index, kind == 'warmup', stats)
            result = run_load(target, api_key, args.rate, seconds, args.concurrency,
                              args.payload_bytes, args.idempotency, args.timeout, args.event_type,
                              timeline.clock, recorder=recorder, stop=stop,
                              first_sequence=sequence)
            sequence += stats.scheduled
            session.end_run(index, kind == 'warmup', result)
            print(f'ingest_load: {kind} {index}: sent={result["requests"]} '
                  f'achieved={result["achievedRate"]}/s accepted={result["acceptedRate"]}/s '
                  f'p99={(result["latencyMs"] or {}).get("p99")} ms '
                  f'statuses={result["statusHistogram"]} errors={result["errorCount"]} '
                  f'classes={result["errorClasses"]}', file=sys.stderr)

    def on_signal(number, _frame):
        # Runs on the main thread, which only waits for the driver (below), so it never holds the
        # locks Stop takes; the driver and the workers see the stop at their next check.
        stop.request({'reason': 'signal', 'signal': signal.Signals(number).name,
                      'at': timeline.now()})

    status = 'failed'
    previous = {}
    log = None
    failure = None
    try:
        previous = {number: signal.signal(number, on_signal)
                    for number in (signal.SIGTERM, signal.SIGINT)}
        log = RequestLog(args.requests_out)
        session.start()
        print(f'ingest_load: started {timeline.now()}; requests recorded in {args.requests_out}',
              file=sys.stderr)
        failure = _on_driver_thread(lambda: drive(log))
        if failure is None:
            reason = (stop.reason or {}).get('reason')
            status = {'fail-fast': 'stopped', 'signal': 'interrupted'}.get(reason, 'complete')
    finally:
        if log is not None:
            log.close()
        session.finish(status, stop.reason)
        for number, handler in previous.items():
            signal.signal(number, handler)
    print(f'ingest_load: report written to {args.out} (status {status})', file=sys.stderr)
    if failure is not None:
        # The class and the place only: an exception's message can quote request data (an
        # http.client error quotes the header value it refused), so no traceback is printed.
        where = traceback.extract_tb(failure.__traceback__)[-1:]
        place = f' at {Path(where[0].filename).name}:{where[0].lineno}' if where else ''
        print(f'ingest_load: internal error {type(failure).__name__}{place}', file=sys.stderr)
        return 1
    if status == 'stopped':
        return EXIT_STOPPED
    if status == 'interrupted':
        return 128 + signal.Signals[stop.reason['signal']].value
    return 0


def _on_driver_thread(target):
    """Runs `target` on a thread while the main thread waits in short joins, so that a signal
    handler (always on the main thread) never interrupts code that holds a lock the handler needs,
    such as threading.Event's inside Event.wait. Returns what `target` raised, or None."""
    raised = []

    def run():
        try:
            target()
        except BaseException as failure:  # the driver's boundary: re-raised on the main thread
            raised.append(failure)

    driver = threading.Thread(target=run, name='ingest-driver')
    driver.start()
    while driver.is_alive():
        driver.join(0.2)
    return raised[0] if raised else None


if __name__ == '__main__':
    sys.exit(main())
