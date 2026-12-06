#!/usr/bin/env python3
"""Check the test shards of the Verify workflow: the plan before the shards run, their results after.

backend/test-shards.txt assigns test classes to shards 1 to N-1; shard N runs every other test
class (backend/build.gradle.kts registers testShard1 to testShardN from the same file;
docs/testing.md, "Test shards"). Standard library only (Python 3.11+).

plan (the default): reads the file and the test sources and fails unless
  - the file is well formed: "shards N" (N >= 2), "floor K M" for every shard and "floor total M"
    (positive integers), and "K <class>" lines with 1 <= K < N, every such shard non-empty;
  - every assigned class is a non-abstract top-level *Test class under backend/src/test/java,
    assigned once, without a @Nested class (Gradle's class filter must name exactly one class);
  - every source file that declares a JUnit test method (@Test, @ParameterizedTest, @RepeatedTest,
    @TestFactory, @TestTemplate) is named *Test, or *Benchmark with a class-level bench tag:
    Gradle hands every test class file to JUnit, which runs any class with tests whatever its name
    (an untagged *Benchmark would run in shard N), while this check finds the test classes by the
    *Test suffix (abstract *Test classes are bases, not test classes);
  - no assigned class carries a class-level e2e or bench tag (no shard would run it);
  - every test class without a class-level e2e or bench tag lands in exactly one shard.
  Class-level tags are @Tag(Tags.E2E), @Tag(Tags.BENCH), @Tag("e2e") or @Tag("bench") on the
  class or on a superclass under backend/src/test/java (JUnit inherits @Tag). A class with only
  some e2e-tagged methods, such as TlsReceiverTest, is not e2e-only: its other tests run in its
  shard. It prints the classes per shard and the e2e-only classes.

summarize --task TASK DIR: prints one line of JSON for the JUnit XML files of DIR (the task's
  test-results directory): the task, its test, skipped and failed totals and the top-level classes
  it ran. CI passes this line from each shard job to the build job.

verify-results SUMMARY...: reads the summaries of testShard1 to testShardN and of e2eTest (files
  with one JSON line each) and fails unless every shard ran without skipped or failed tests and at
  least its floor, the shards together ran at least the total floor, every class ran only in its
  own shard, every assigned class ran in its shard, every other test class ran in shard N, and
  every e2e-only class (class-level e2e tag) ran in e2eTest. A class's presence in e2eTest never
  excuses its absence from its shard.

Exit status 1 on any problem, 2 on a usage error.
"""
import argparse
import json
import re
import sys
import xml.etree.ElementTree as ElementTree
from pathlib import Path

DEFAULT_ROOT = Path(__file__).resolve().parent.parent
PLAN_FILE = 'backend/test-shards.txt'
TEST_SOURCES = 'backend/src/test/java'
E2E_TASK = 'e2eTest'

CLASS_NAME = re.compile(r'[a-z][a-z0-9_]*(?:\.[a-z][a-z0-9_]*)*\.[A-Z][A-Za-z0-9_]*')
TEST_ANNOTATION = re.compile(
    r'^\s*@(?:Test|ParameterizedTest|RepeatedTest|TestFactory|TestTemplate)\b', re.MULTILINE)
NESTED_ANNOTATION = re.compile(r'^\s*@Nested\b', re.MULTILINE)
TAG_ANNOTATION = re.compile(r'@Tag\(\s*(?:Tags\.(E2E|BENCH)|"(e2e|bench)")\s*\)')


class PlanError(Exception):
    """The plan file cannot be read."""


def parse_plan(text):
    """Returns (count, floors, assignments) of a plan file; assignments are (line, shard, class)."""
    count = None
    floors = {}
    assignments = []
    problems = []
    for number, raw in enumerate(text.splitlines(), start=1):
        line = raw.split('#', 1)[0].strip()
        if not line:
            continue
        fields = line.split()
        if fields[0] == 'shards' and len(fields) == 2 and fields[1].isdigit():
            if count is not None:
                problems.append(f'{PLAN_FILE}:{number}: a second "shards" line')
            count = int(fields[1])
        elif fields[0] == 'floor' and len(fields) == 3 and fields[2].isdigit():
            if fields[1] in floors:
                problems.append(f'{PLAN_FILE}:{number}: a second floor for {fields[1]}')
            floors[fields[1]] = int(fields[2])
        elif len(fields) == 2 and fields[0].isdigit():
            assignments.append((number, int(fields[0]), fields[1]))
        else:
            problems.append(f'{PLAN_FILE}:{number}: unreadable line "{line}"')
    if count is None:
        problems.append(f'{PLAN_FILE}: no "shards N" line')
    if problems:
        raise PlanError('\n'.join(problems))
    return count, floors, assignments


def test_sources(root):
    """Maps every top-level class of the test sources to its source text."""
    base = root / TEST_SOURCES
    sources = {}
    for path in sorted(base.rglob('*.java')):
        name = '.'.join(path.relative_to(base).with_suffix('').parts)
        sources[name] = path.read_text(encoding='utf-8')
    return sources


def is_abstract(name, text):
    simple = name.rsplit('.', 1)[1]
    return re.search(rf'^\s*(?:public\s+)?abstract\s+class\s+{simple}\b', text, re.MULTILINE) is not None


def test_classes(sources):
    """The non-abstract top-level *Test classes: the classes the test task runs."""
    return sorted(name for name, text in sources.items()
                  if name.endswith('Test') and not is_abstract(name, text))


def _declaration(name, text):
    simple = name.rsplit('.', 1)[1]
    return re.search(
        rf'^[ \t]*(?:(?:public|protected|private|abstract|final|static|sealed|non-sealed)\s+)*'
        rf'class\s+{simple}\b(?P<tail>[^{{]*)', text, re.MULTILINE)


def class_tags(name, sources, seen=()):
    """The class-level e2e/bench tags of a top-level class, its source superclasses' included.

    The annotations are read between the class declaration and the end of the code before it (the
    last ';' or '*/'). A superclass is followed when exactly one top-level class of the test
    sources has its simple name. A tag this misses makes the class look untagged, so the results
    check expects it in a shard and fails: the reading fails closed.
    """
    text = sources.get(name)
    declaration = _declaration(name, text) if text else None
    if declaration is None:
        return set()
    head = text[:declaration.start()]
    head = head[max(head.rfind(';'), head.rfind('*/')) + 1:]
    tags = {(constant or literal).lower() for constant, literal in TAG_ANNOTATION.findall(head)}
    extends = re.search(r'\bextends\s+([A-Za-z_][\w.]*)', declaration.group('tail'))
    if extends:
        simple = extends.group(1).rsplit('.', 1)[-1]
        parents = [other for other in sources if other.rsplit('.', 1)[1] == simple]
        if len(parents) == 1 and parents[0] not in seen:
            tags |= class_tags(parents[0], sources, (*seen, name))
    return tags


def check_plan(root):
    """Returns (problems, shards, e2e_only): shards maps each shard to its sorted classes, e2e_only
    lists the classes with a class-level e2e tag, which only e2eTest runs."""
    try:
        count, floors, assignments = parse_plan((root / PLAN_FILE).read_text(encoding='utf-8'))
    except PlanError as error:
        return str(error).splitlines(), {}, []
    except OSError as error:
        return [f'{PLAN_FILE}: {error.strerror}'], {}, []
    problems = []
    if count < 2:
        problems.append(f'{PLAN_FILE}: "shards {count}": at least 2 shards')
    for key in [str(shard) for shard in range(1, count + 1)] + ['total']:
        if floors.get(key, 0) < 1:
            problems.append(f'{PLAN_FILE}: no positive "floor {key}"')
    for key in sorted(set(floors) - {str(shard) for shard in range(1, count + 1)} - {'total'}):
        problems.append(f'{PLAN_FILE}: floor for unknown shard {key}')

    sources = test_sources(root)
    classes = test_classes(sources)
    known = set(classes)
    tags = {name: class_tags(name, sources) for name in sources}
    for name, text in sorted(sources.items()):
        if not TEST_ANNOTATION.search(text) or name.endswith('Test'):
            continue
        if not name.endswith('Benchmark'):
            problems.append(f'{TEST_SOURCES}: {name} declares tests but is not named *Test or '
                            '*Benchmark; the shards find test classes by that suffix')
        elif 'bench' not in tags[name] and not is_abstract(name, text):
            problems.append(f'{TEST_SOURCES}: {name} declares tests without a class-level bench tag; '
                            f'Gradle would run it in shard {count}, which this check cannot plan')
    tagged = {name for name in classes if tags[name] & {'e2e', 'bench'}}

    planned = {shard: [] for shard in range(1, count + 1)}
    assigned_at = {}
    for line, shard, name in assignments:
        where = f'{PLAN_FILE}:{line}'
        if not 1 <= shard < count:
            problems.append(f'{where}: shard {shard} cannot be assigned; shards 1 to {count - 1} take '
                            f'assigned classes and shard {count} takes the rest')
        elif not CLASS_NAME.fullmatch(name):
            problems.append(f'{where}: "{name}" is not a fully qualified class name (no patterns)')
        elif name not in known:
            problems.append(f'{where}: {name} is not a test class under {TEST_SOURCES}')
        elif name in tagged:
            problems.append(f'{where}: {name} has a class-level {"/".join(sorted(tags[name]))} tag; '
                            'no shard runs it')
        elif NESTED_ANNOTATION.search(sources[name]):
            problems.append(f'{where}: {name} declares a @Nested class; leave it to shard {count}')
        elif name in assigned_at:
            problems.append(f'{where}: {name} is already assigned at line {assigned_at[name]}')
        else:
            assigned_at[name] = line
            planned[shard].append(name)
    for shard in range(1, count):
        if not planned[shard]:
            problems.append(f'{PLAN_FILE}: shard {shard} has no class; an empty filter would run '
                            'every test')
    planned[count] = [name for name in classes if name not in assigned_at and name not in tagged]

    owners = {}
    for shard, names in planned.items():
        for name in names:
            owners.setdefault(name, []).append(shard)
    for name in classes:
        if name not in tagged and len(owners.get(name, [])) != 1:
            problems.append(f'{name}: in shards {owners.get(name, [])}, expected exactly one')
    e2e_only = sorted(name for name in classes if 'e2e' in tags[name])
    return problems, {shard: sorted(names) for shard, names in planned.items()}, e2e_only


def summarize(task, directory):
    """The JUnit XML totals and top-level classes of one test task's results directory."""
    tests = skipped = failed = 0
    classes = set()
    for path in sorted(Path(directory).glob('TEST-*.xml')):
        suite = ElementTree.parse(path).getroot()
        tests += int(suite.get('tests', 0))
        skipped += int(suite.get('skipped', 0))
        failed += int(suite.get('failures', 0)) + int(suite.get('errors', 0))
        classes.add(suite.get('name', '').split('$', 1)[0])
    return {'task': task, 'tests': tests, 'skipped': skipped, 'failed': failed,
            'classes': sorted(classes)}


def verify_results(root, summaries):
    """Returns the problems of the shards' and e2eTest's summaries against the plan."""
    problems, planned, e2e_only = check_plan(root)
    if problems:
        return ['the plan is invalid:'] + problems
    count, floors, _ = parse_plan((root / PLAN_FILE).read_text(encoding='utf-8'))
    by_task = {}
    for summary in summaries:
        task = summary.get('task')
        if task in by_task:
            problems.append(f'{task}: two summaries')
        by_task[task] = summary
    expected = {f'testShard{shard}' for shard in range(1, count + 1)} | {E2E_TASK}
    for task in sorted(expected - set(by_task)):
        problems.append(f'{task}: no summary')
    for task in sorted(set(by_task) - expected):
        problems.append(f'{task}: not a shard of {PLAN_FILE} and not {E2E_TASK}')
    if problems:
        return problems

    for task, summary in sorted(by_task.items()):
        if summary['skipped'] or summary['failed']:
            problems.append(f'{task}: {summary["skipped"]} skipped and {summary["failed"]} failed tests')
    e2e_classes = set(by_task[E2E_TASK]['classes'])
    ran_in = {}
    total = 0
    for shard in range(1, count + 1):
        summary = by_task[f'testShard{shard}']
        total += summary['tests']
        if summary['tests'] < floors[str(shard)]:
            problems.append(f'testShard{shard}: ran {summary["tests"]} tests, floor {floors[str(shard)]}')
        ran = set(summary['classes'])
        for name in ran:
            ran_in.setdefault(name, []).append(shard)
        for name in sorted(ran - set(planned[shard])):
            problems.append(f'testShard{shard}: ran {name}, which the plan puts elsewhere')
        for name in sorted(set(planned[shard]) - ran):
            if shard < count:
                problems.append(f'testShard{shard}: did not run its assigned class {name}')
            else:
                problems.append(f'{name}: ran in no shard (a class with untagged tests runs in '
                                f'testShard{count}, even when {E2E_TASK} runs its e2e-tagged ones)')
    for name in e2e_only:
        if name not in e2e_classes:
            problems.append(f'{name}: has a class-level e2e tag but did not run in {E2E_TASK}')
    for name, shards in sorted(ran_in.items()):
        if len(shards) > 1:
            problems.append(f'{name}: ran in shards {shards}')
    if total < floors['total']:
        problems.append(f'the shards ran {total} tests together, floor {floors["total"]}')
    return problems


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument('--root', type=Path, default=DEFAULT_ROOT, help=argparse.SUPPRESS)
    commands = parser.add_subparsers(dest='command')
    commands.add_parser('plan', help='check backend/test-shards.txt against the test sources')
    summary_parser = commands.add_parser('summarize', help='summarize one task\'s JUnit XML')
    summary_parser.add_argument('--task', required=True)
    summary_parser.add_argument('directory', type=Path)
    results_parser = commands.add_parser('verify-results', help='check the shards\' summaries')
    results_parser.add_argument('summaries', nargs='+', type=Path)
    args = parser.parse_args(argv)

    if args.command == 'summarize':
        if not args.directory.is_dir():
            print(f'{args.directory}: no such results directory', file=sys.stderr)
            return 2
        print(json.dumps(summarize(args.task, args.directory), separators=(',', ':')))
        return 0
    if args.command == 'verify-results':
        summaries = []
        for path in args.summaries:
            try:
                summaries.append(json.loads(path.read_text(encoding='utf-8')))
            except (OSError, ValueError) as error:
                print(f'{path}: unreadable summary ({error})')
                return 1
        problems = verify_results(args.root, summaries)
        for problem in problems:
            print(problem)
        if problems:
            print(f'{len(problems)} problem(s) with the test shards\' results.')
            return 1
        totals = ', '.join(f'{s["task"]} {s["tests"]}' for s in sorted(summaries, key=lambda s: s['task']))
        print(f'Every test class ran in exactly one shard; tests per task: {totals}.')
        return 0

    problems, planned, e2e_only = check_plan(args.root)
    for problem in problems:
        print(problem)
    if problems:
        print(f'{len(problems)} problem(s) in the test shard plan; see docs/testing.md, "Test shards".')
        return 1
    for shard, names in planned.items():
        print(f'testShard{shard}: {len(names)} classes')
    print(f'{E2E_TASK}: {len(e2e_only)} e2e-only classes (class-level e2e tag)')
    print(f'Every one of the {sum(len(n) for n in planned.values())} other test classes is in exactly one shard.')
    return 0


if __name__ == '__main__':
    sys.exit(main())
