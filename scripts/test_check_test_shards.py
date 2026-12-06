"""Unit tests for scripts/check-test-shards.py (the test shards of the Verify workflow)."""
import contextlib
import importlib.util
import io
import json
import tempfile
import unittest
from pathlib import Path

spec = importlib.util.spec_from_file_location(
    'test_shards', Path(__file__).with_name('check-test-shards.py'))
test_shards = importlib.util.module_from_spec(spec)
spec.loader.exec_module(test_shards)

SOURCES = {
    'com/acme/store/StoreTest.java': 'class StoreTest {\n  @Test\n  void a() {}\n}\n',
    'com/acme/store/PlanTest.java': 'class PlanTest {\n  @ParameterizedTest\n  void a() {}\n}\n',
    'com/acme/api/ApiTest.java': 'class ApiTest {\n  @Test\n  void a() {}\n}\n',
    'com/acme/api/NestedTest.java': 'class NestedTest {\n  @Nested\n  class Inner {\n    @Test\n    void a() {}\n  }\n}\n',
    'com/acme/e2e/EndToEndTest.java': '@Tag(Tags.E2E)\nclass EndToEndTest {\n  @Test\n  void a() {}\n}\n',
    'com/acme/e2e/AbstractEngineTest.java': 'import x;\n@Tag(Tags.E2E)\nabstract class AbstractEngineTest {}\n',
    'com/acme/e2e/InheritedEndToEndTest.java': 'class InheritedEndToEndTest extends AbstractEngineTest {\n  @Test\n  void a() {}\n}\n',
    'com/acme/tls/MixedTest.java': ('/** Untagged tests and one e2e-tagged test. */\nclass MixedTest {\n  @Test\n  void a() {}\n\n'
                                    '  @Tag(Tags.E2E)\n  @Test\n  void b() {}\n}\n'),
    'com/acme/support/AbstractBaseTest.java': 'public abstract class AbstractBaseTest {\n  @Test\n  void inherited() {}\n}\n',
    'com/acme/support/Fixture.java': 'public final class Fixture {}\n',
    'com/acme/bench/LoadBenchmark.java': '@Tag(Tags.BENCH)\n@Timeout(60)\nclass LoadBenchmark {\n  @Test\n  void a() {}\n}\n',
}
PLAN = '''# fixture plan
shards 3
floor 1 2
floor 2 1
floor 3 3
floor total 6
1 com.acme.store.StoreTest  # heavy
2 com.acme.store.PlanTest
'''


def write_tree(root, plan=PLAN, sources=None):
    files = {test_shards.PLAN_FILE: plan}
    for relative, text in (SOURCES if sources is None else sources).items():
        files[f'{test_shards.TEST_SOURCES}/{relative}'] = text
    for relative, text in files.items():
        path = root / relative
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text(text, encoding='utf-8')


def summary(task, tests, classes, skipped=0, failed=0):
    return {'task': task, 'tests': tests, 'skipped': skipped, 'failed': failed, 'classes': classes}


VALID_RESULTS = [
    summary('testShard1', 2, ['com.acme.store.StoreTest']),
    summary('testShard2', 1, ['com.acme.store.PlanTest']),
    summary('testShard3', 3, ['com.acme.api.ApiTest', 'com.acme.api.NestedTest', 'com.acme.tls.MixedTest']),
    summary('e2eTest', 3, ['com.acme.e2e.EndToEndTest', 'com.acme.e2e.InheritedEndToEndTest', 'com.acme.tls.MixedTest']),
]


class TestShardPlanTest(unittest.TestCase):

    def _check(self, plan=PLAN, sources=None):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            write_tree(root, plan, sources)
            problems, planned, _ = test_shards.check_plan(root)
            return problems, planned

    def _e2e_only(self, sources=None):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            write_tree(root, PLAN, sources)
            return test_shards.check_plan(root)[2]

    # ==================== PLAN TESTS ====================

    def test_givenValidPlan_whenChecked_thenEveryTestClassInExactlyOneShard(self):
        # When
        problems, planned = self._check()

        # Then: abstract bases, helpers and benchmarks are no test classes; e2e-only classes are in
        # no shard; shard 3 takes the rest, the class with one e2e-tagged method included
        self.assertEqual([], problems)
        self.assertEqual({
            1: ['com.acme.store.StoreTest'],
            2: ['com.acme.store.PlanTest'],
            3: ['com.acme.api.ApiTest', 'com.acme.api.NestedTest', 'com.acme.tls.MixedTest'],
        }, planned)

    def test_givenClassLevelAndMethodLevelTags_whenPlanned_thenOnlyClassLevelOrInheritedE2eTagMakesE2eOnly(self):
        # When
        e2e_only = self._e2e_only()

        # Then: the inherited class-level tag counts; a method-level tag does not
        self.assertEqual(['com.acme.e2e.EndToEndTest', 'com.acme.e2e.InheritedEndToEndTest'], e2e_only)

    def test_givenClassAssignedToTwoShards_whenChecked_thenViolation(self):
        # Given
        plan = PLAN + '2 com.acme.store.StoreTest\n'

        # When
        problems, _ = self._check(plan)

        # Then
        self.assertEqual(1, len(problems))
        self.assertIn('com.acme.store.StoreTest is already assigned at line 7', problems[0])

    def test_givenInvalidAssignments_whenChecked_thenOneViolationEach(self):
        cases = {
            'stale class': ('1 com.acme.store.GoneTest\n', 'is not a test class'),
            'abstract base': ('1 com.acme.support.AbstractBaseTest\n', 'is not a test class'),
            'helper': ('1 com.acme.support.Fixture\n', 'is not a test class'),
            'pattern': ('1 com.acme.api.*\n', 'not a fully qualified class name'),
            'nested class': ('1 com.acme.api.NestedTest\n', 'declares a @Nested class'),
            'e2e-only class': ('1 com.acme.e2e.EndToEndTest\n', 'class-level e2e tag; no shard runs it'),
            'inherited e2e tag': ('1 com.acme.e2e.InheritedEndToEndTest\n', 'class-level e2e tag'),
            'last shard': ('3 com.acme.api.ApiTest\n', 'shard 3 cannot be assigned'),
            'unknown shard': ('4 com.acme.api.ApiTest\n', 'shard 4 cannot be assigned'),
        }
        for case, (line, message) in cases.items():
            with self.subTest(case):
                # When
                problems, _ = self._check(PLAN + line)

                # Then
                self.assertEqual(1, len(problems), problems)
                self.assertIn(message, problems[0])

    def test_givenBrokenPlanFile_whenChecked_thenViolation(self):
        cases = {
            'no shards line': (PLAN.replace('shards 3\n', ''), 'no "shards N" line'),
            'one shard': (PLAN.replace('shards 3', 'shards 1'), 'at least 2 shards'),
            'missing floor': (PLAN.replace('floor 3 3\n', ''), 'no positive "floor 3"'),
            'missing total floor': (PLAN.replace('floor total 6\n', ''), 'no positive "floor total"'),
            'floor of unknown shard': (PLAN + 'floor 7 1\n', 'floor for unknown shard 7'),
            'unreadable line': (PLAN + 'run everything\n', 'unreadable line'),
            'empty shard': (PLAN.replace('2 com.acme.store.PlanTest\n', ''), 'shard 2 has no class'),
        }
        for case, (plan, message) in cases.items():
            with self.subTest(case):
                # When
                problems, _ = self._check(plan)

                # Then
                self.assertTrue(any(message in problem for problem in problems), problems)

    def test_givenTestsInClassWithoutTestSuffix_whenChecked_thenViolation(self):
        # Given
        sources = dict(SOURCES)
        sources['com/acme/api/ApiTests.java'] = 'class ApiTests {\n  @Test\n  void a() {}\n}\n'

        # When
        problems, _ = self._check(sources=sources)

        # Then
        self.assertEqual(1, len(problems))
        self.assertIn('com.acme.api.ApiTests declares tests but is not named *Test', problems[0])

    def test_givenUntaggedBenchmarkWithTests_whenChecked_thenViolationBecauseGradleWouldRunItInTheLastShard(self):
        # Given: Gradle hands the class to JUnit, which runs it in shard 3 whatever its name
        sources = dict(SOURCES)
        sources['com/acme/bench/LoadBenchmark.java'] = 'class LoadBenchmark {\n  @Test\n  void a() {}\n}\n'

        # When
        problems, _ = self._check(sources=sources)

        # Then
        self.assertEqual(1, len(problems))
        self.assertIn('com.acme.bench.LoadBenchmark declares tests without a class-level bench tag', problems[0])

    def test_givenRepositoryPlan_whenChecked_thenValid(self):
        # When
        problems, planned, e2e_only = test_shards.check_plan(test_shards.DEFAULT_ROOT)

        # Then: TlsReceiverTest has untagged tests besides its e2e-tagged one, so it is in a shard
        self.assertEqual([], problems)
        self.assertGreater(len(planned), 1)
        self.assertIn('com.hookrelay.testsupport.tls.TlsReceiverTest', planned[len(planned)])
        self.assertNotIn('com.hookrelay.testsupport.tls.TlsReceiverTest', e2e_only)
        self.assertIn('com.hookrelay.delivery.EndToEndDeliveryIntegrationTest', e2e_only)

    # ==================== SUMMARY TESTS ====================

    def test_givenJunitXmlWithNestedClass_whenSummarized_thenTotalsAndTopLevelClasses(self):
        with tempfile.TemporaryDirectory() as tmp:
            # Given
            directory = Path(tmp)
            (directory / 'TEST-com.acme.api.NestedTest$Inner.xml').write_text(
                '<testsuite name="com.acme.api.NestedTest$Inner" tests="2" skipped="0" failures="0" errors="0"/>')
            (directory / 'TEST-com.acme.api.ApiTest.xml').write_text(
                '<testsuite name="com.acme.api.ApiTest" tests="3" skipped="1" failures="1" errors="1"/>')
            (directory / 'ignored.txt').write_text('not a result')

            # When
            result = test_shards.summarize('testShard3', directory)

        # Then
        self.assertEqual(summary('testShard3', 5, ['com.acme.api.ApiTest', 'com.acme.api.NestedTest'],
                                 skipped=1, failed=2), result)

    # ==================== RESULT TESTS ====================

    def _verify(self, results):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            write_tree(root)
            return test_shards.verify_results(root, results)

    def test_givenEveryClassRanInItsShard_whenResultsVerified_thenNoProblem(self):
        # When
        problems = self._verify(VALID_RESULTS)

        # Then: the e2e-only classes ran in e2eTest instead of shard 3
        self.assertEqual([], problems)

    def test_givenBrokenResults_whenVerified_thenProblem(self):
        shard3 = VALID_RESULTS[2]
        cases = {
            'class ran in two shards': (
                {1: summary('testShard2', 2, ['com.acme.store.PlanTest', 'com.acme.api.ApiTest'])},
                'ran com.acme.api.ApiTest, which the plan puts elsewhere'),
            'class ran in no shard': (
                {2: summary('testShard3', 3, ['com.acme.api.ApiTest', 'com.acme.tls.MixedTest'])},
                'com.acme.api.NestedTest: ran in no shard'),
            'mixed class missing from its shard although e2eTest ran it': (
                {2: summary('testShard3', 3, ['com.acme.api.ApiTest', 'com.acme.api.NestedTest'])},
                'com.acme.tls.MixedTest: ran in no shard'),
            'e2e-only class missing from e2eTest': (
                {3: summary('e2eTest', 2, ['com.acme.e2e.EndToEndTest', 'com.acme.tls.MixedTest'])},
                'com.acme.e2e.InheritedEndToEndTest: has a class-level e2e tag but did not run in e2eTest'),
            'e2e-only class ran in a shard': (
                {2: summary('testShard3', 4, [*VALID_RESULTS[2]['classes'], 'com.acme.e2e.EndToEndTest'])},
                'testShard3: ran com.acme.e2e.EndToEndTest, which the plan puts elsewhere'),
            'assigned class did not run': (
                {0: summary('testShard1', 2, [])}, 'did not run its assigned class com.acme.store.StoreTest'),
            'shard below floor': ({0: summary('testShard1', 1, ['com.acme.store.StoreTest'])},
                                  'testShard1: ran 1 tests, floor 2'),
            'shards below total floor': (
                {2: summary('testShard3', 2, shard3['classes'])}, 'the shards ran 5 tests together, floor 6'),
            'skipped test': ({1: summary('testShard2', 1, ['com.acme.store.PlanTest'], skipped=1)},
                             '1 skipped and 0 failed tests'),
            'failed e2e test': ({3: summary('e2eTest', 3, VALID_RESULTS[3]['classes'], failed=1)},
                                'e2eTest: 0 skipped and 1 failed tests'),
            'missing shard summary': ({}, 'testShard2: no summary'),
            'unknown task': ({3: summary('integrationTest', 1, [])}, 'integrationTest: not a shard'),
        }
        for case, (replacements, message) in cases.items():
            with self.subTest(case):
                # Given
                results = list(VALID_RESULTS)
                for index, replacement in replacements.items():
                    results[index] = replacement
                if case == 'missing shard summary':
                    results = [results[0], results[2], results[3]]

                # When
                problems = self._verify(results)

                # Then
                self.assertTrue(any(message in problem for problem in problems), problems)

    def test_givenSummaryFiles_whenVerifyResultsCommandRuns_thenExitStatusFollowsProblems(self):
        with tempfile.TemporaryDirectory() as tmp:
            # Given
            root = Path(tmp)
            write_tree(root)
            files = []
            for index, result in enumerate(VALID_RESULTS):
                path = root / f'summary-{index}.json'
                path.write_text(json.dumps(result))
                files.append(str(path))
            broken = root / 'summary-broken.json'
            broken.write_text(json.dumps(summary('testShard1', 0, [])))

            # When
            output = io.StringIO()
            with contextlib.redirect_stdout(output):
                passing = test_shards.main(['--root', str(root), 'verify-results', *files])
                failing = test_shards.main(['--root', str(root), 'verify-results', str(broken), *files[1:]])

        # Then
        self.assertEqual(0, passing)
        self.assertEqual(1, failing)
        self.assertIn('Every test class ran in exactly one shard', output.getvalue())
        self.assertIn('testShard1: ran 0 tests, floor 2', output.getvalue())


if __name__ == '__main__':
    unittest.main()
