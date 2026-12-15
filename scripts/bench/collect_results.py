#!/usr/bin/env python3
"""Collect benchmark result files into one compact recorded summary (remediation steps R5.4, R5.4b).

Reads every JSON result in a report directory (the files the Gradle `bench` task and
scripts/bench/ingest_load.py write), refuses any result without an environment fingerprint (a
number without its environment is not evidence), and writes one summary, for example
docs/capacity/results/2026-12-02-0123abc.json. The summary keeps, per scenario, the key numbers:
the median and spread of the measured runs, each measured run's value, the nearest-rank p50/p95/p99
of the pooled samples, the derived throughput, the floor, the targets and a few per-run details
(claims, empty claims, fairness counts, status histograms); plus one machine description, the
measured commits and the label. Raw EXPLAIN dumps (*-plan.json), per-sample timelines and the
repeated environment blocks are left out: the full files are the nightly job's 90-day artifact,
and --full-out writes the old full collection next to the summary when a run needs it.

--summarise converts an already collected full file (schemaVersion 1) into the summary format.

The label says what the measurement is: "reference: ..." only for the reference environment (the
GitHub-hosted ubuntu-24.04 runner of the nightly bench job), "non-reference: <machine>" otherwise.

Standard library only (Python 3.11+). Exit status 1 when a result is unusable or none is found.
"""
import argparse
import json
import sys
from datetime import datetime, timezone
from pathlib import Path

FULL_SCHEMA_VERSION = 1
SUMMARY_SCHEMA_VERSION = 2
PLAN_SUFFIX = '-plan.json'
TARGETS_STATUS = ('APPROVED by the HookRelay maintainer on 2026-12-02 (ruling X-16); every target '
                  'applies to the reference environment: the GitHub-hosted ubuntu-24.04 runner of '
                  'the nightly bench job')
REFERENCE_ENVIRONMENT = 'GitHub-hosted ubuntu-24.04 runner, nightly bench job'

# Scalar fields of a result that the summary keeps as they are.
RESULT_FIELDS = ('benchmark', 'description', 'metric', 'unit', 'datasetSize', 'median', 'p50',
                 'p95', 'p99', 'samplesMetric', 'latencyUnit', 'medianMessagesPerSecond',
                 'medianAcceptedRate', 'statusHistogram', 'errorCount', 'serverErrors',
                 'latencyDefinition')
# Configuration keys worth repeating in a summary.
CONFIGURATION_FIELDS = ('cadence', 'batchSize', 'maxBatchesPerPoll', 'maxImmediatePolls',
                        'pollIntervalMs', 'engines', 'projects', 'endpointsPerProject',
                        'receiverDelayMs', 'workersPerEngine', 'maxConcurrentPerProject',
                        'ratePerProjectPerSecond', 'pollingIntervalMs', 'minClaimIntervalMs',
                        'admissionCeilingPerEngine', 'planCacheMode', 'rate', 'durationSeconds',
                        'concurrency', 'payloadBytes', 'ingestRate', 'outageSeconds')
# Per-run details kept for each measured run.
RUN_FIELDS = ('value', 'messagesPerSecond', 'rounds', 'polls', 'batches', 'channelsOpenedPerSecond',
              'publishFailures', 'secondsToLastDelivered', 'claims', 'emptyClaims', 'handBacks',
              'receiverDuplicates', 'attemptOutcomes', 'acceptedRate', 'serverErrors',
              'rateLimited', 'hotAttemptsPerSecond', 'hotMostStartsInOneSecond', 'd04')
# Per-run distributions of which the summary keeps the nearest-rank p99 (the pooled p50, p95 and
# p99 of the measured runs are on the scenario).
RUN_DISTRIBUTIONS = ('latencyMs', 'claimStatementMs', 'laneCycleMs', 'healthyClaimToAttemptMs')
FAIRNESS_FIELDS = ('pollsWithCapacity', 'excusedContentionSkips', 'violations',
                   'pollsWithViolationsThatClaimedNothing')
# Fields of results without runs (the outage drill, outbox lag) that are too large to keep.
DROPPED_FIELDS = ('environment', 'timeline', 'runs', 'samples', 'configuration', 'summary',
                  'floor', 'targets', 'startedAt', 'finishedAt', 'schemaVersion')


def collect(directory, label, include_plans=False):
    """Return (full document, problems) for the result files of `directory` (schemaVersion 1)."""
    results, problems = {}, []
    for path in sorted(Path(directory).glob('*.json')):
        if path.name.endswith(PLAN_SUFFIX) and not include_plans:
            continue
        try:
            report = json.loads(path.read_text(encoding='utf-8'))
        except (OSError, json.JSONDecodeError) as failure:
            problems.append(f'{path.name}: unreadable ({type(failure).__name__})')
            continue
        if path.name.endswith(PLAN_SUFFIX):
            results[path.stem] = report
            continue
        if not isinstance(report, dict) or not isinstance(report.get('environment'), dict):
            problems.append(f'{path.name}: no environment fingerprint')
            continue
        if report.get('status', 'complete') != 'complete':
            # ingest_load.py's checkpoint or early-stop report (game day R9.2-D7): not a result
            problems.append(f'{path.name}: not a complete run (status {report["status"]})')
            continue
        results[path.stem] = report
    if not results and not problems:
        problems.append(f'no result files in {directory}')
    document = {
        'schemaVersion': FULL_SCHEMA_VERSION,
        'label': label,
        'collectedAt': datetime.now(timezone.utc).isoformat(),
        'commits': commits(results),
        'targetsStatus': TARGETS_STATUS,
        'results': results,
    }
    return document, problems


def commits(results):
    """The distinct measured commit SHAs of `results`, sorted."""
    return sorted({report['environment'].get('commit', {}).get('sha', 'unavailable')
                   for report in results.values()
                   if isinstance(report, dict) and isinstance(report.get('environment'), dict)})


def summarise(full, label=None):
    """The compact summary (schemaVersion 2) of a full collected document."""
    results = {name: report for name, report in full.get('results', {}).items()
               if isinstance(report, dict) and not name.endswith('-plan')}
    environments = [report['environment'] for report in results.values()
                    if isinstance(report.get('environment'), dict)]
    summary = {
        'schemaVersion': SUMMARY_SCHEMA_VERSION,
        'format': 'summary (full per-benchmark files: the nightly job artifact)',
        'label': label or full.get('label'),
        'collectedAt': full.get('collectedAt'),
        'commits': commit_states(results),
        'machine': machine(environments),
        'targetsStatus': TARGETS_STATUS,
    }
    recorded = full.get('targetsStatus')
    if recorded and recorded != TARGETS_STATUS:
        # A recording made before the approval keeps the status it was made under.
        summary['targetsStatusAtRecording'] = recorded
    summary['referenceEnvironment'] = REFERENCE_ENVIRONMENT
    summary['scenarios'] = {name: scenario(report) for name, report in sorted(results.items())}
    return summary


def commit_states(results):
    """One entry per measured commit SHA with its tracked-changes state, sorted by SHA.

    When the results of one SHA disagree (a clean and a dirty tree measured under the same commit),
    the entry says `conflicting` and keeps every scenario's own state, so neither measurement is
    described as the other.
    """
    by_sha = {}
    for name, report in sorted(results.items()):
        environment = report.get('environment')
        if not isinstance(environment, dict):
            continue
        commit = environment.get('commit', {})
        by_sha.setdefault(commit.get('sha', 'unavailable'), {})[name] = \
            commit.get('trackedChanges', 'unknown')
    entries = []
    for sha, scenarios in sorted(by_sha.items()):
        states = set(scenarios.values())
        if len(states) == 1:
            entries.append({'sha': sha, 'trackedChanges': states.pop()})
        else:
            entries.append({'sha': sha, 'trackedChanges': 'conflicting',
                            'trackedChangesByScenario': scenarios})
    return entries


def machine(environments):
    """One description of the machine: the benchmark JVM's fingerprint and the load generator's."""
    jvm = next((e for e in environments if 'jdk' in e), None)
    generator = next((e for e in environments if 'python' in e), None)
    reference = jvm or generator or {}
    description = {
        'cpu': reference.get('cpu'),
        'memoryGiB': gib(reference.get('memoryBytes')),
        'os': reference.get('os'),
        'docker': docker(reference.get('docker')),
        'ci': reference.get('ci'),
    }
    if jvm:
        description['benchmarkJvm'] = {
            'jdk': jvm.get('jdk'),
            'maxHeapGiB': gib(jvm.get('jvm', {}).get('maxHeapBytes')),
            'containerImages': [image.get('image') for image in jvm.get('containerImages', [])],
        }
    if generator:
        description['loadGenerator'] = {'python': generator.get('python'),
                                        'os': generator.get('os')}
    return {key: value for key, value in description.items() if value is not None}


def docker(fingerprint):
    if not isinstance(fingerprint, dict):
        return None
    return {'serverVersion': fingerprint.get('serverVersion'),
            'operatingSystem': fingerprint.get('operatingSystem'),
            'cpus': fingerprint.get('cpus'),
            'memoryGiB': gib(fingerprint.get('memoryBytes'))}


def gib(value):
    try:
        return round(int(value) / 2 ** 30, 1)
    except (TypeError, ValueError):
        return None


def scenario(report):
    """The key numbers of one result."""
    if 'runs' not in report or not isinstance(report.get('runs'), list):
        return {key: value for key, value in report.items()
                if key not in DROPPED_FIELDS and not (isinstance(value, list) and len(value) > 20)}
    summary = {key: report[key] for key in RESULT_FIELDS if key in report}
    configuration = report.get('configuration', {})
    kept = {key: configuration[key] for key in CONFIGURATION_FIELDS if key in configuration}
    if kept:
        summary['configuration'] = kept
    spread = report.get('summary', {})
    if spread:
        summary['spreadPercent'] = spread.get('spreadPercent')
        summary['min'] = spread.get('min')
        summary['max'] = spread.get('max')
    measured = [run for run in report['runs'] if isinstance(run, dict) and not run.get('warmup')]
    summary['measuredRuns'] = [run_details(run, report.get('metric')) for run in measured]
    if isinstance(report.get('floor'), dict):
        summary['floor'] = {key: report['floor'].get(key)
                            for key in ('description', 'comparison', 'limit', 'observed', 'met')}
    if report.get('targets'):
        summary['targets'] = [{'target': target.get('target'), 'status': target.get('status')}
                              for target in report['targets']]
    if report.get('findings'):
        summary['findings'] = report['findings']
    return summary


def run_details(run, metric=None):
    """A measured run's key details. A run without `value` (ingest_load.py's runs) keeps the field
    its report names as `metric` (for B3 `achievedRate`), the run's primary result."""
    details = {key: run[key] for key in RUN_FIELDS if key in run}
    if 'value' not in run and isinstance(metric, str) and metric in run:
        details[metric] = run[metric]
    if isinstance(run.get('fairness'), dict):
        details['fairness'] = {key: run['fairness'][key] for key in FAIRNESS_FIELDS
                               if key in run['fairness']}
    for name in RUN_DISTRIBUTIONS:
        if isinstance(run.get(name), dict) and 'p99' in run[name]:
            details[name.replace('Ms', 'P99Ms')] = run[name]['p99']
    return details


def render(value, indent=0, width=140):
    """JSON text with every object or array that fits in `width` columns on one line."""
    compact = json.dumps(value, separators=(', ', ': '))
    if not isinstance(value, (dict, list)) or indent + len(compact) <= width:
        return compact
    inner = ' ' * (indent + 2)
    if isinstance(value, dict):
        items = [f'{inner}{json.dumps(key)}: {render(item, indent + 2, width)}'
                 for key, item in value.items()]
        return '{\n' + ',\n'.join(items) + '\n' + ' ' * indent + '}'
    items = [inner + render(item, indent + 2, width) for item in value]
    return '[\n' + ',\n'.join(items) + '\n' + ' ' * indent + ']'


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument('--reports', type=Path, default=Path('backend/build/reports/bench'))
    parser.add_argument('--summarise', type=Path,
                        help='convert this full collected file (schemaVersion 1) instead')
    parser.add_argument('--label',
                        help='what the measurement is, e.g. "non-reference: implementer\'s laptop"')
    parser.add_argument('--out', type=Path, required=True)
    parser.add_argument('--full-out', type=Path,
                        help='also write the full collection (schemaVersion 1) here')
    parser.add_argument('--include-plans', action='store_true')
    args = parser.parse_args(argv)
    if args.summarise:
        try:
            full = json.loads(args.summarise.read_text(encoding='utf-8'))
        except (OSError, json.JSONDecodeError) as failure:
            print(f'collect_results: {args.summarise}: unreadable ({type(failure).__name__})',
                  file=sys.stderr)
            return 1
        if full.get('schemaVersion') != FULL_SCHEMA_VERSION or 'results' not in full:
            print(f'collect_results: {args.summarise}: not a full collection', file=sys.stderr)
            return 1
        summary = summarise(full, args.label)
    else:
        if not args.label:
            parser.error('--label is required when collecting a report directory')
        full, problems = collect(args.reports, args.label, args.include_plans)
        for problem in problems:
            print(f'collect_results: {problem}', file=sys.stderr)
        if problems:
            return 1
        if args.full_out:
            args.full_out.parent.mkdir(parents=True, exist_ok=True)
            args.full_out.write_text(json.dumps(full, indent=2) + '\n', encoding='utf-8')
        summary = summarise(full)
    args.out.parent.mkdir(parents=True, exist_ok=True)
    args.out.write_text(render(summary) + '\n', encoding='utf-8')
    print(f'collect_results: {len(summary["scenarios"])} scenarios written to {args.out}',
          file=sys.stderr)
    return 0


if __name__ == '__main__':
    sys.exit(main())
