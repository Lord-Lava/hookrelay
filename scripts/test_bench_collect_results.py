"""Unit tests for scripts/bench/collect_results.py (remediation step R5.4)."""
import contextlib
import importlib.util
import io
import json
import tempfile
import unittest
from pathlib import Path

spec = importlib.util.spec_from_file_location(
    'collect_results', Path(__file__).with_name('bench') / 'collect_results.py')
collect_results = importlib.util.module_from_spec(spec)
spec.loader.exec_module(collect_results)

ENVIRONMENT = {'commit': {'sha': 'a' * 40}, 'cpu': {'model': 'test'}}


class CollectResultsTest(unittest.TestCase):

    def setUp(self):
        self.directory = tempfile.TemporaryDirectory()
        self.reports = Path(self.directory.name) / 'bench'
        self.reports.mkdir()

    def tearDown(self):
        self.directory.cleanup()

    def write(self, name, value):
        (self.reports / name).write_text(json.dumps(value), encoding='utf-8')

    def run_main(self, *extra):
        out = Path(self.directory.name) / 'results' / 'result.json'
        with contextlib.redirect_stderr(io.StringIO()):
            status = collect_results.main(['--reports', str(self.reports), '--label',
                                           'non-reference: unit test', '--out', str(out), *extra])
        return status, out

    def test_results_with_fingerprints_are_collected_by_name_and_plans_left_out(self):
        self.write('outbox-drain-10k.json', {'benchmark': 'outbox-drain-10k', 'median': 20.7,
                                             'environment': ENVIRONMENT})
        self.write('ingest-100.json', {'benchmark': 'ingest', 'environment': ENVIRONMENT})
        self.write('claim-plan-300k-custom-plan.json', [{'Plan': {}}])

        status, out = self.run_main()

        self.assertEqual(status, 0)
        document = json.loads(out.read_text(encoding='utf-8'))
        self.assertEqual(sorted(document['results']), ['ingest-100', 'outbox-drain-10k'])
        self.assertEqual(document['commits'], ['a' * 40])
        self.assertEqual(document['label'], 'non-reference: unit test')
        self.assertIn('PROPOSED', document['targetsStatus'])

    def test_plans_are_included_on_request(self):
        self.write('outbox-drain-10k.json', {'environment': ENVIRONMENT})
        self.write('claim-plan-300k-custom-plan.json', [{'Plan': {}}])

        status, out = self.run_main('--include-plans')

        self.assertEqual(status, 0)
        self.assertIn('claim-plan-300k-custom-plan',
                      json.loads(out.read_text(encoding='utf-8'))['results'])

    def test_result_without_environment_fingerprint_is_refused(self):
        self.write('outbox-drain-10k.json', {'benchmark': 'outbox-drain-10k', 'median': 20.7})

        status, out = self.run_main()

        self.assertEqual(status, 1)
        self.assertFalse(out.exists())

    def test_empty_report_directory_is_refused(self):
        status, out = self.run_main()

        self.assertEqual(status, 1)
        self.assertFalse(out.exists())


if __name__ == '__main__':
    unittest.main()
