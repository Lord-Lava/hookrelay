#!/usr/bin/env python3
"""Collect benchmark result files into one recorded result (remediation step R5.4).

Reads every JSON result in a report directory (the files the Gradle `bench` task and
scripts/bench/ingest_load.py write), refuses any result without an environment fingerprint (a
number without its environment is not evidence), and writes one file keyed by result name, for
example docs/capacity/results/2026-12-02-0123abc.json. Raw EXPLAIN dumps (*-plan.json) are left
out unless --include-plans is given. The label says what the measurement is, for example
"non-reference: implementer's laptop"; every target inside stays PROPOSED until it is approved.

Standard library only (Python 3.11+). Exit status 1 when a result is unusable or none is found.
"""
import argparse
import json
import sys
from datetime import datetime, timezone
from pathlib import Path

SCHEMA_VERSION = 1
PLAN_SUFFIX = '-plan.json'


def collect(directory, label, include_plans=False):
    """Return (document, problems) for the result files of `directory`."""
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
        results[path.stem] = report
    if not results and not problems:
        problems.append(f'no result files in {directory}')
    commits = sorted({report['environment'].get('commit', {}).get('sha', 'unavailable')
                      for report in results.values()
                      if isinstance(report, dict) and 'environment' in report})
    document = {
        'schemaVersion': SCHEMA_VERSION,
        'label': label,
        'collectedAt': datetime.now(timezone.utc).isoformat(),
        'commits': commits,
        'targetsStatus': 'PROPOSED until approved by the maintainer (ruling X-16)',
        'results': results,
    }
    return document, problems


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument('--reports', type=Path, default=Path('backend/build/reports/bench'))
    parser.add_argument('--label', required=True,
                        help='what the measurement is, e.g. "non-reference: implementer\'s laptop"')
    parser.add_argument('--out', type=Path, required=True)
    parser.add_argument('--include-plans', action='store_true')
    args = parser.parse_args(argv)
    document, problems = collect(args.reports, args.label, args.include_plans)
    for problem in problems:
        print(f'collect_results: {problem}', file=sys.stderr)
    if problems:
        return 1
    args.out.parent.mkdir(parents=True, exist_ok=True)
    args.out.write_text(json.dumps(document, indent=2) + '\n', encoding='utf-8')
    print(f'collect_results: {len(document["results"])} results written to {args.out}',
          file=sys.stderr)
    return 0


if __name__ == '__main__':
    sys.exit(main())
