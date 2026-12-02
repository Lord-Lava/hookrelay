#!/usr/bin/env python3
"""Open-loop ingest load generator for POST /v1/events (remediation step R5.4, benchmark B3).

Sends events at a fixed offered rate for a fixed duration. The loop is open: request i is
scheduled at start + i / rate whatever the server does, so a slow server shows up as latency and
not as a lower offered rate. Each worker thread owns one keep-alive http.client connection.
Latency is measured from a request's scheduled time, so waiting for a free connection counts
(no coordinated omission); the service time from the actual send is reported as well.

Non-2xx responses are counted per status and never raised; connection failures and timeouts are
counted as errors by exception type. The report records the environment fingerprint (CPU, memory,
operating system, Python, Docker engine, commit) and never contains the API key.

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
import concurrent.futures
import http.client
import ipaddress
import json
import math
import os
import platform
import ssl
import subprocess
import sys
import threading
import time
import uuid
from dataclasses import dataclass
from datetime import datetime, timezone
from fractions import Fraction
from pathlib import Path
from urllib.parse import urlsplit

SCHEMA_VERSION = 1
EVENTS_PATH = '/v1/events'
REPO_ROOT = Path(__file__).resolve().parents[2]
COMMAND_TIMEOUT_SECONDS = 20
START_LEAD_SECONDS = 0.05


# ==================== STATISTICS ====================

def nearest_rank(samples, percentile):
    """The nearest-rank percentile: the sample at rank ceil(p / 100 * n) of the ascending order."""
    if not samples:
        raise ValueError('at least one sample is required')
    if not 0 < percentile <= 100:
        raise ValueError('percentile must be greater than 0 and at most 100')
    ordered = sorted(samples)
    # Exact decimal arithmetic: 95 * 20 / 100 must be rank 19, not 20 after a rounding error.
    rank = math.ceil(Fraction(str(percentile)) * len(ordered) / 100)
    return ordered[max(1, rank) - 1]


def median(values):
    ordered = sorted(values)
    if not ordered:
        raise ValueError('at least one value is required')
    middle = len(ordered) // 2
    if len(ordered) % 2:
        return ordered[middle]
    return (ordered[middle - 1] + ordered[middle]) / 2


def distribution(samples):
    """Count, extremes, mean and nearest-rank p50/p95/p99, or None without samples."""
    if not samples:
        return None
    return {
        'count': len(samples),
        'min': round(min(samples), 3),
        'p50': round(nearest_rank(samples, 50), 3),
        'p95': round(nearest_rank(samples, 95), 3),
        'p99': round(nearest_rank(samples, 99), 3),
        'max': round(max(samples), 3),
        'mean': round(sum(samples) / len(samples), 3),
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

    def connect(self, timeout):
        if self.scheme == 'https':
            # The platform's default trust store, certificate and host name verified (explicit,
            # so no interpreter-wide default can turn verification off for the API key's sake).
            return http.client.HTTPSConnection(self.host, self.port, timeout=timeout,
                                               context=ssl.create_default_context())
        return http.client.HTTPConnection(self.host, self.port, timeout=timeout)


@dataclass(frozen=True)
class Outcome:
    status: object          # HTTP status code, or None when no response arrived
    error: object           # exception type name, or None
    latency_ms: float       # completion minus scheduled time
    service_ms: float       # completion minus actual send
    send_delay_ms: float    # actual send minus scheduled time (generator saturation)
    completed_at: float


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
        self.run_id = uuid.uuid4().hex
        self.local = threading.local()
        self.lock = threading.Lock()
        self.connections = []

    def send(self, sequence, scheduled):
        body = event_body(self.event_type, self.payload_bytes, sequence)
        headers = {'Content-Type': 'application/json', 'X-Api-Key': self.api_key}
        if self.idempotency == 'unique':
            headers['Idempotency-Key'] = f'bench-{self.run_id}-{sequence}'
        connection = getattr(self.local, 'connection', None)
        if connection is None:
            connection = self.target.connect(self.timeout)
            self.local.connection = connection
            with self.lock:
                self.connections.append(connection)
        sent = self.clock()
        try:
            connection.request('POST', self.target.path_prefix + EVENTS_PATH, body=body,
                               headers=headers)
            response = connection.getresponse()
            response.read()
            status, error = response.status, None
        except (OSError, http.client.HTTPException) as failure:
            # Includes refused connections, resets and socket timeouts; the next request of this
            # thread reconnects. Counted, never raised.
            connection.close()
            self.local.connection = None
            status, error = None, type(failure).__name__
        done = self.clock()
        return Outcome(status, error, (done - scheduled) * 1000, (done - sent) * 1000,
                       (sent - scheduled) * 1000, done)

    def close(self):
        with self.lock:
            for connection in self.connections:
                connection.close()
            self.connections.clear()


def run_load(target, api_key, rate, duration, concurrency, payload_bytes, idempotency,
             timeout, event_type, clock=time.perf_counter, sleep=time.sleep):
    """One open-loop run: floor(rate * duration) requests scheduled 1 / rate apart."""
    total = int(rate * duration)
    sender = Sender(target, api_key, event_type, payload_bytes, idempotency, timeout, clock)
    futures = []
    start = clock() + START_LEAD_SECONDS
    last_submitted = start
    with concurrent.futures.ThreadPoolExecutor(max_workers=concurrency,
                                               thread_name_prefix='ingest') as executor:
        for sequence in range(total):
            scheduled = start + sequence / rate
            wait = scheduled - clock()
            if wait > 0:
                sleep(wait)  # open-loop pacing: the purpose of the generator, not synchronisation
            futures.append(executor.submit(sender.send, sequence, scheduled))
            last_submitted = clock()
        outcomes = [future.result() for future in futures]
    sender.close()
    return summarise_run(outcomes, total, rate, start, last_submitted)


def summarise_run(outcomes, total, rate, start, last_submitted):
    answered = [o for o in outcomes if o.status is not None]
    accepted = [o for o in answered if 200 <= o.status < 300]
    errors = {}
    for outcome in outcomes:
        if outcome.error is not None:
            errors[outcome.error] = errors.get(outcome.error, 0) + 1
    histogram = {}
    for outcome in answered:
        key = str(outcome.status)
        histogram[key] = histogram.get(key, 0) + 1
    finished = max((o.completed_at for o in outcomes), default=start)
    elapsed = max(finished - start, 1e-9)
    # Sending spans total - 1 intervals; add one interval so a perfect pacer reports `rate`.
    send_span = max(last_submitted - start, 0) + 1 / rate
    return {
        'requests': total,
        'answered': len(answered),
        'accepted': len(accepted),
        'errorCount': sum(errors.values()),
        'errors': dict(sorted(errors.items())),
        'statusHistogram': dict(sorted(histogram.items())),
        'serverErrors': sum(c for s, c in histogram.items() if s.startswith('5')),
        'rateLimited': histogram.get('429', 0),
        'elapsedSeconds': round(elapsed, 3),
        'achievedSendRate': round(total / send_span, 3) if total else 0.0,
        'achievedRate': round(len(answered) / elapsed, 3),
        'acceptedRate': round(len(accepted) / elapsed, 3),
        'latencyMs': distribution([o.latency_ms for o in answered]),
        'acceptedLatencyMs': distribution([o.latency_ms for o in accepted]),
        'serviceTimeMs': distribution([o.service_ms for o in answered]),
        'sendDelayMs': distribution([o.send_delay_ms for o in outcomes]),
    }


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

def build_report(configuration, runs, fingerprint, started_at):
    measured = [run for run in runs if not run['warmup']]
    answered = [run for run in measured if run['latencyMs'] is not None]
    histogram = {}
    for run in measured:
        for status, count in run['statusHistogram'].items():
            histogram[status] = histogram.get(status, 0) + count
    report = {
        'schemaVersion': SCHEMA_VERSION,
        'benchmark': 'ingest',
        'tool': 'scripts/bench/ingest_load.py',
        'description': 'B3: open-loop POST /v1/events at a fixed offered rate',
        'configuration': configuration,
        'metric': 'achievedRate',
        'unit': 'responses/s',
        'median': round(median([run['achievedRate'] for run in measured]), 3),
        'medianAcceptedRate': round(median([run['acceptedRate'] for run in measured]), 3),
        'p50': round(median([run['latencyMs']['p50'] for run in answered]), 3) if answered else None,
        'p95': round(median([run['latencyMs']['p95'] for run in answered]), 3) if answered else None,
        'p99': round(median([run['latencyMs']['p99'] for run in answered]), 3) if answered else None,
        'latencyUnit': 'ms (median over measured runs of each run nearest-rank percentile)',
        'statusHistogram': dict(sorted(histogram.items())),
        'errorCount': sum(run['errorCount'] for run in measured),
        'serverErrors': sum(run['serverErrors'] for run in measured),
        'runs': runs,
        'startedAt': started_at,
        'finishedAt': datetime.now(timezone.utc).isoformat(),
        'environment': fingerprint,
    }
    return report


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
    args = parser.parse_args(argv)
    if args.rate <= 0 or args.duration <= 0 or args.concurrency < 1 or args.runs < 1 \
            or args.warmup < 0 or args.payload_bytes < 0 or args.timeout <= 0:
        parser.error('rate, duration, timeout and runs must be positive; concurrency at least 1')
    return args


def main(argv=None):
    args = parse_arguments(argv)
    api_key = args.key if args.key is not None else os.environ.get(args.key_env, '')
    if not api_key:
        print('ingest_load: no API key (empty --key or unset --key-env variable)', file=sys.stderr)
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
    }
    started_at = datetime.now(timezone.utc).isoformat()
    plan = ([('warmup', args.warmup)] if args.warmup > 0 else []) + \
        [('run', args.duration)] * args.runs
    runs = []
    for index, (kind, seconds) in enumerate(plan):
        result = run_load(target, api_key, args.rate, seconds, args.concurrency,
                          args.payload_bytes, args.idempotency, args.timeout, args.event_type)
        runs.append({'index': index, 'warmup': kind == 'warmup', **result})
        print(f'ingest_load: {kind} {index}: sent={result["requests"]} '
              f'achieved={result["achievedRate"]}/s accepted={result["acceptedRate"]}/s '
              f'p99={(result["latencyMs"] or {}).get("p99")} ms '
              f'statuses={result["statusHistogram"]} errors={result["errorCount"]}',
              file=sys.stderr)
    report = build_report(configuration, runs, environment(), started_at)
    args.out.parent.mkdir(parents=True, exist_ok=True)
    args.out.write_text(json.dumps(report, indent=2) + '\n', encoding='utf-8')
    print(f'ingest_load: report written to {args.out}', file=sys.stderr)
    return 0


if __name__ == '__main__':
    sys.exit(main())
