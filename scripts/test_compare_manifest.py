"""Unit tests of scripts/backup/compare-manifest.py (remediation step R8.5); no infrastructure."""
import importlib.util
import json
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

SCRIPT = Path(__file__).resolve().parent / 'backup' / 'compare-manifest.py'


def load():
    spec = importlib.util.spec_from_file_location('compare_manifest', SCRIPT)
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


def manifest(events=10, deliveries=10, version='25', rank=25, **extra):
    tables = {'events': events, 'deliveries': deliveries, 'organizations': 1,
              'flyway_schema_history': rank}
    tables.update(extra)
    return {'tables': tables, 'flyway': {'installed_rank': rank, 'version': version},
            'database_bytes': 1, 'generated_at': '2026-12-04T00:00:00Z'}


class CompareManifestTest(unittest.TestCase):
    def setUp(self):
        self.module = load()

    def test_givenIdenticalManifests_whenCompared_thenPass(self):
        self.assertEqual(self.module.compare_exact(manifest(), manifest()), [])

    def test_givenRowCountMismatch_whenCompared_thenFailNamesTable(self):
        problems = self.module.compare_exact(manifest(), manifest(events=9))
        self.assertEqual(len(problems), 1)
        self.assertIn('events', problems[0])
        self.assertIn('10', problems[0])
        self.assertIn('9', problems[0])

    def test_givenMissingTable_whenCompared_thenFail(self):
        actual = manifest()
        del actual['tables']['deliveries']
        problems = self.module.compare_exact(manifest(), actual)
        self.assertEqual(len(problems), 1)
        self.assertIn('deliveries', problems[0])
        self.assertIn('missing', problems[0])

    def test_givenUnexpectedTable_whenCompared_thenFail(self):
        problems = self.module.compare_exact(manifest(), manifest(extra_table=1))
        self.assertEqual(len(problems), 1)
        self.assertIn('extra_table', problems[0])

    def test_givenFlywayVersionMismatch_whenCompared_thenFail(self):
        problems = self.module.compare_exact(manifest(), manifest(version='24', rank=24))
        self.assertTrue(any('flyway' in problem for problem in problems))

    def test_givenPitrExpectation_whenRestoredCountsBetweenBatches_thenPass(self):
        lower, upper = manifest(events=100, deliveries=100), manifest(events=200, deliveries=200)
        restored = manifest(events=100, deliveries=100)
        self.assertEqual(self.module.compare_range(lower, upper, restored, exact_tables=['events', 'deliveries']), [])

    def test_givenPitrExpectation_whenRestoredHoldsBatchTwoRows_thenFail(self):
        lower, upper = manifest(events=100, deliveries=100), manifest(events=200, deliveries=200)
        restored = manifest(events=200, deliveries=200)
        problems = self.module.compare_range(lower, upper, restored, exact_tables=['events', 'deliveries'])
        self.assertEqual(len(problems), 2)
        self.assertTrue(any('events' in problem for problem in problems))
        self.assertTrue(any('deliveries' in problem for problem in problems))

    def test_givenRestoredCountBelowLowerBound_whenRangeCompared_thenFail(self):
        problems = self.module.compare_range(manifest(events=100), manifest(events=200), manifest(events=99))
        self.assertEqual(len(problems), 1)
        self.assertIn('below', problems[0])

    def test_givenRestoredCountAboveUpperBound_whenRangeCompared_thenFail(self):
        problems = self.module.compare_range(manifest(events=100), manifest(events=200), manifest(events=201))
        self.assertEqual(len(problems), 1)
        self.assertIn('above', problems[0])

    def test_givenShrinkingTable_whenRestoredCountBetweenBounds_thenPass(self):
        # Retention or outbox cleanup deleted rows between the before and after manifests.
        problems = self.module.compare_range(manifest(events=200), manifest(events=100), manifest(events=150))
        self.assertEqual(problems, [])

    def test_givenShrinkingTable_whenRestoredCountOutsideBounds_thenFail(self):
        below = self.module.compare_range(manifest(events=200), manifest(events=100), manifest(events=99))
        above = self.module.compare_range(manifest(events=200), manifest(events=100), manifest(events=201))
        self.assertEqual(len(below), 1)
        self.assertIn('below', below[0])
        self.assertEqual(len(above), 1)
        self.assertIn('above', above[0])

    def test_givenFlywayVersionDiffersFromUpperBound_whenRangeCompared_thenFail(self):
        problems = self.module.compare_range(manifest(version='25', rank=25),
                                             manifest(version='26', rank=26),
                                             manifest(version='25', rank=25))
        self.assertEqual(len(problems), 1)
        self.assertIn('upper bound', problems[0])

    def test_givenFlywayVersionDiffersFromLowerBound_whenRangeCompared_thenFail(self):
        problems = self.module.compare_range(manifest(version='25', rank=25),
                                             manifest(version='26', rank=26),
                                             manifest(version='26', rank=26))
        self.assertEqual(len(problems), 1)
        self.assertIn('lower bound', problems[0])

    def test_givenMismatchingManifests_whenRunAsCommand_thenExitsNonZeroWithoutPayload(self):
        with tempfile.TemporaryDirectory() as directory:
            expected, actual = Path(directory) / 'e.json', Path(directory) / 'a.json'
            expected.write_text(json.dumps(manifest()))
            actual.write_text(json.dumps(manifest(events=1)))
            result = subprocess.run([sys.executable, str(SCRIPT), '--expected', str(expected), '--actual', str(actual)],
                                    capture_output=True, text=True)
        self.assertEqual(result.returncode, 1)
        self.assertIn('events', result.stderr)


if __name__ == '__main__':
    unittest.main()
