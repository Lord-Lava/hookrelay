#!/usr/bin/env python3
"""Compare a restored database's manifest with the expected one (remediation step R8.5).

A manifest is the JSON that manifest.sql prints: {"tables": {name: row count}, "flyway":
{"installed_rank", "version"}, "database_bytes", "generated_at"}. It holds counts only, never row
contents. Two modes:

  exact  --expected E --actual A
         every table of E exists in A with the same count and A has no other table; the Flyway
         installed_rank and version are equal.
  range  --lower L --upper U --actual A [--exact-tables t1,t2]
         every table's count in A lies between L and U (a dump taken while the system runs, or a
         point-in-time restore between two known states); the tables named by --exact-tables must
         equal L, which is how a restore to T1 proves it holds batch 1 and nothing of batch 2. The
         Flyway version must equal L's (and U's).

Exit status 0 = PASS, 1 = mismatch (problems on stderr), 2 = unreadable input. Standard library only.
"""
import argparse
import json
import sys


def _tables(manifest):
    return manifest.get('tables') or {}


def _flyway(manifest):
    flyway = manifest.get('flyway') or {}
    return flyway.get('installed_rank'), flyway.get('version')


def _flyway_problems(expected, actual, label='expected'):
    if _flyway(expected) != _flyway(actual):
        return [f'flyway history differs: {label} rank/version {_flyway(expected)}, restored {_flyway(actual)}']
    return []


def compare_exact(expected, actual):
    problems = []
    expected_tables, actual_tables = _tables(expected), _tables(actual)
    for name in sorted(expected_tables):
        if name not in actual_tables:
            problems.append(f'table {name} is missing from the restored database')
        elif expected_tables[name] != actual_tables[name]:
            problems.append(f'table {name}: expected {expected_tables[name]} rows, restored {actual_tables[name]}')
    for name in sorted(set(actual_tables) - set(expected_tables)):
        problems.append(f'table {name} is not in the expected manifest')
    return problems + _flyway_problems(expected, actual)


def compare_range(lower, upper, actual, exact_tables=()):
    problems = []
    lower_tables, upper_tables, actual_tables = _tables(lower), _tables(upper), _tables(actual)
    for name in sorted(lower_tables):
        if name not in actual_tables:
            problems.append(f'table {name} is missing from the restored database')
            continue
        count = actual_tables[name]
        # A table can shrink between the two manifests (retention and outbox cleanup run while the
        # dump is taken), so the bounds are ordered per table before they are compared.
        bound_a, bound_b = lower_tables[name], upper_tables.get(name, lower_tables[name])
        low, high = min(bound_a, bound_b), max(bound_a, bound_b)
        if count < low:
            problems.append(f'table {name}: {count} rows, below the lower bound {low}')
        elif count > high:
            problems.append(f'table {name}: {count} rows, above the upper bound {high}')
        elif name in exact_tables and count != lower_tables[name]:
            problems.append(f'table {name}: {count} rows, expected exactly {lower_tables[name]}')
    for name in sorted(set(actual_tables) - set(lower_tables)):
        problems.append(f'table {name} is not in the expected manifest')
    for name in exact_tables:
        if name not in lower_tables:
            problems.append(f'exact table {name} is not in the manifest')
    problems += _flyway_problems(lower, actual, 'lower bound')
    problems += _flyway_problems(upper, actual, 'upper bound')
    return problems


def load(path):
    try:
        with open(path, encoding='utf-8') as handle:
            return json.load(handle)
    except (OSError, ValueError) as error:
        print(f'compare-manifest: cannot read {path}: {error}', file=sys.stderr)
        sys.exit(2)


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument('--actual', required=True)
    parser.add_argument('--expected')
    parser.add_argument('--lower')
    parser.add_argument('--upper')
    parser.add_argument('--exact-tables', default='')
    args = parser.parse_args(argv)
    actual = load(args.actual)
    if args.expected:
        problems = compare_exact(load(args.expected), actual)
    elif args.lower and args.upper:
        exact = [name for name in args.exact_tables.split(',') if name]
        problems = compare_range(load(args.lower), load(args.upper), actual, exact)
    else:
        parser.error('give --expected, or --lower and --upper')
    for problem in problems:
        print('MISMATCH: ' + problem, file=sys.stderr)
    print('manifest comparison: ' + ('PASS' if not problems else f'FAIL ({len(problems)} problems)'))
    return 1 if problems else 0


if __name__ == '__main__':
    sys.exit(main())
