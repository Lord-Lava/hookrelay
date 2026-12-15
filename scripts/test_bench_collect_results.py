"""Unit tests for scripts/bench/collect_results.py (remediation steps R5.4 and R5.4b)."""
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

ENVIRONMENT = {
    'commit': {'sha': 'a' * 40, 'trackedChanges': 'none'},
    'cpu': {'model': 'test cpu', 'logicalCores': 4},
    'memoryBytes': 8 * 2 ** 30,
    'os': {'name': 'Linux'},
    'jdk': {'version': '25.0.5'},
    'jvm': {'maxHeapBytes': 2 * 2 ** 30, 'inputArguments': ['-Xmx2g']},
    'docker': {'serverVersion': '29', 'cpus': '4', 'memoryBytes': str(4 * 2 ** 30)},
    'containerImages': [{'image': 'postgres:18.7-alpine', 'id': 'sha256:' + 'b' * 64}],
}

DRAIN = {
    'benchmark': 'outbox-drain-10k', 'description': 'B1', 'metric': 'drainSeconds', 'unit': 's',
    'datasetSize': 10000, 'median': 4.1, 'p50': 50.0, 'p95': 60.0, 'p99': 70.0,
    'samplesMetric': 'roundMs', 'configuration': {'batchSize': 25, 'maxImmediatePolls': 4},
    'summary': {'median': 4.1, 'min': 4.0, 'max': 4.3, 'spreadPercent': 7.3},
    'runs': [{'index': 0, 'warmup': True, 'value': 5.0, 'samples': {'p50': 1}},
             {'index': 1, 'warmup': False, 'value': 4.0, 'messagesPerSecond': 2500.0,
              'batchTimer': {'p99Ms': 3.0}},
             {'index': 2, 'warmup': False, 'value': 4.1, 'messagesPerSecond': 2439.0},
             {'index': 3, 'warmup': False, 'value': 4.3, 'messagesPerSecond': 2325.6}],
    'floor': {'description': '<= 60 s', 'comparison': '<=', 'limit': 60.0, 'observed': 4.1,
              'met': True},
    'targets': [{'target': '>= 500 msg/s', 'status': 'APPROVED'}],
    'environment': ENVIRONMENT,
}


class CollectResultsTest(unittest.TestCase):

    def setUp(self):
        self.directory = tempfile.TemporaryDirectory()
        self.reports = Path(self.directory.name) / 'bench'
        self.reports.mkdir()

    def tearDown(self):
        self.directory.cleanup()

    def write(self, name, value, directory=None):
        path = (directory or self.reports) / name
        path.write_text(json.dumps(value), encoding='utf-8')
        return path

    def run_main(self, *arguments):
        with contextlib.redirect_stderr(io.StringIO()):
            return collect_results.main(list(arguments))

    def out(self, name='result.json'):
        return Path(self.directory.name) / 'results' / name

    def test_summary_keeps_key_numbers_per_scenario_one_machine_and_the_commit(self):
        self.write('outbox-drain-10k.json', DRAIN)
        self.write('claim-plan-300k-custom-plan.json', [{'Plan': {}}])

        status = self.run_main('--reports', str(self.reports), '--label', 'non-reference: unit',
                               '--out', str(self.out()))

        self.assertEqual(status, 0)
        summary = json.loads(self.out().read_text(encoding='utf-8'))
        self.assertEqual(summary['schemaVersion'], 2)
        self.assertEqual(summary['label'], 'non-reference: unit')
        self.assertEqual(summary['commits'], [{'sha': 'a' * 40, 'trackedChanges': 'none'}])
        self.assertIn('APPROVED', summary['targetsStatus'])
        self.assertIn('ubuntu-24.04', summary['referenceEnvironment'])
        self.assertEqual(summary['machine']['cpu']['model'], 'test cpu')
        self.assertEqual(summary['machine']['memoryGiB'], 8.0)
        self.assertEqual(summary['machine']['benchmarkJvm']['containerImages'],
                         ['postgres:18.7-alpine'])
        self.assertEqual(list(summary['scenarios']), ['outbox-drain-10k'])
        drain = summary['scenarios']['outbox-drain-10k']
        self.assertEqual(drain['median'], 4.1)
        self.assertEqual((drain['p50'], drain['p95'], drain['p99']), (50.0, 60.0, 70.0))
        self.assertEqual(drain['spreadPercent'], 7.3)
        self.assertEqual([run['value'] for run in drain['measuredRuns']], [4.0, 4.1, 4.3])
        self.assertEqual(drain['measuredRuns'][0]['messagesPerSecond'], 2500.0)
        self.assertTrue(drain['floor']['met'])
        self.assertEqual(drain['targets'], [{'target': '>= 500 msg/s', 'status': 'APPROVED'}])
        self.assertNotIn('targetsStatusAtRecording', summary)
        self.assertEqual(drain['configuration'], {'batchSize': 25, 'maxImmediatePolls': 4})
        text = self.out().read_text(encoding='utf-8')
        self.assertNotIn('inputArguments', text)
        self.assertNotIn('"samples"', text)

    def test_full_collection_is_written_on_request(self):
        self.write('outbox-drain-10k.json', DRAIN)

        status = self.run_main('--reports', str(self.reports), '--label', 'non-reference: unit',
                               '--out', str(self.out()), '--full-out', str(self.out('full.json')))

        self.assertEqual(status, 0)
        full = json.loads(self.out('full.json').read_text(encoding='utf-8'))
        self.assertEqual(full['schemaVersion'], 1)
        self.assertEqual(full['results']['outbox-drain-10k']['environment'], ENVIRONMENT)

    def test_existing_full_collection_is_converted_to_the_summary(self):
        full = {'schemaVersion': 1, 'label': 'non-reference: old laptop', 'collectedAt': 'then',
                'commits': ['a' * 40], 'targetsStatus': 'PROPOSED until approved',
                'results': {'outbox-drain-10k': DRAIN,
                            'drill': {'benchmark': 'drill', 'peakNotPublished': 8994,
                                      'timeline': [{'n': index} for index in range(100)],
                                      'environment': ENVIRONMENT}}}
        source = self.write('full.json', full, Path(self.directory.name))

        status = self.run_main('--summarise', str(source), '--out', str(self.out()))

        self.assertEqual(status, 0)
        summary = json.loads(self.out().read_text(encoding='utf-8'))
        self.assertEqual(summary['label'], 'non-reference: old laptop')
        self.assertEqual(sorted(summary['scenarios']), ['drill', 'outbox-drain-10k'])
        self.assertEqual(summary['scenarios']['drill'],
                         {'benchmark': 'drill', 'peakNotPublished': 8994})
        # The status the recording was made under is kept next to the current one.
        self.assertEqual(summary['targetsStatusAtRecording'], 'PROPOSED until approved')
        self.assertIn('APPROVED', summary['targetsStatus'])

    def test_summary_of_a_file_that_is_not_a_full_collection_is_refused(self):
        source = self.write('summary.json', {'schemaVersion': 2, 'scenarios': {}},
                            Path(self.directory.name))

        status = self.run_main('--summarise', str(source), '--out', str(self.out()))

        self.assertEqual(status, 1)
        self.assertFalse(self.out().exists())

    def test_result_without_environment_fingerprint_is_refused(self):
        self.write('outbox-drain-10k.json', {'benchmark': 'outbox-drain-10k', 'median': 20.7})

        status = self.run_main('--reports', str(self.reports), '--label', 'non-reference: unit',
                               '--out', str(self.out()))

        self.assertEqual(status, 1)
        self.assertFalse(self.out().exists())

    def test_givenIngestReportThatDidNotComplete_whenCollected_thenRefused(self):
        # Given: ingest_load.py's checkpoint and early-stop reports (game day R9.2-D7)
        for status in ('running', 'stopped', 'interrupted', 'failed'):
            with self.subTest(status=status):
                for path in self.reports.glob('*.json'):
                    path.unlink()
                self.write('ingest-100.json', {'benchmark': 'ingest', 'metric': 'achievedRate',
                                               'status': status, 'median': 99.5,
                                               'environment': ENVIRONMENT, 'runs': []})

                # When
                document, problems = collect_results.collect(self.reports, 'non-reference: unit')

                # Then
                self.assertEqual(problems, [f'ingest-100.json: not a complete run (status {status})'])
                self.assertNotIn('ingest-100', document['results'])

    def test_givenCompleteIngestReport_whenCollected_thenKept(self):
        # Given
        self.write('ingest-100.json', {'benchmark': 'ingest', 'metric': 'achievedRate',
                                       'status': 'complete', 'median': 99.5,
                                       'environment': ENVIRONMENT, 'runs': []})

        # When
        document, problems = collect_results.collect(self.reports, 'non-reference: unit')

        # Then
        self.assertEqual(problems, [])
        self.assertIn('ingest-100', document['results'])

    def test_empty_report_directory_is_refused(self):
        status = self.run_main('--reports', str(self.reports), '--label', 'non-reference: unit',
                               '--out', str(self.out()))

        self.assertEqual(status, 1)
        self.assertFalse(self.out().exists())

    def test_ingest_runs_keep_the_declared_metric_and_jvm_runs_keep_value(self):
        ingest = {'benchmark': 'ingest', 'metric': 'achievedRate', 'unit': 'responses/s',
                  'median': 99.5, 'environment': {**ENVIRONMENT, 'python': '3.13'},
                  'runs': [{'index': 0, 'warmup': True, 'achievedRate': 10.0},
                           {'index': 1, 'warmup': False, 'achievedRate': 99.5,
                            'acceptedRate': 60.0, 'statusHistogram': {'202': 60, '429': 40}},
                           {'index': 2, 'warmup': False, 'achievedRate': 99.7,
                            'acceptedRate': 99.7}]}
        self.write('ingest.json', ingest)
        self.write('outbox-drain-10k.json', DRAIN)

        status = self.run_main('--reports', str(self.reports), '--label', 'non-reference: unit',
                               '--out', str(self.out()))

        self.assertEqual(status, 0)
        scenarios = json.loads(self.out().read_text(encoding='utf-8'))['scenarios']
        self.assertEqual(scenarios['ingest']['measuredRuns'],
                         [{'acceptedRate': 60.0, 'achievedRate': 99.5},
                          {'acceptedRate': 99.7, 'achievedRate': 99.7}])
        drain_runs = scenarios['outbox-drain-10k']['measuredRuns']
        self.assertEqual([run['value'] for run in drain_runs], [4.0, 4.1, 4.3])
        self.assertTrue(all('drainSeconds' not in run for run in drain_runs))

    def test_givenHotEndpointLaneResult_whenCollected_thenLaneAndGapNumbersKept(self):
        d04 = {'withinCount': 1444, 'outsideCount': 4837, 'excludedSlowAttemptCount': 0}
        lane = {'benchmark': 'hot-endpoint-phase-a', 'metric': 'hotD04GapsOutside', 'unit': 'gaps',
                'median': 4837.0, 'environment': ENVIRONMENT,
                'configuration': {'ratePerProjectPerSecond': 20, 'minClaimIntervalMs': 25},
                'runs': [{'index': 0, 'warmup': False, 'value': 4837.0,
                          'hotAttemptsPerSecond': 18.0, 'hotMostStartsInOneSecond': 21,
                          'd04': d04, 'laneCycleMs': {'p50': 32.3, 'p99': 321.4},
                          'healthyClaimToAttemptMs': {'p50': 36.7, 'p99': 263.0}}]}
        self.write('hot-endpoint-phase-a.json', lane)

        status = self.run_main('--reports', str(self.reports), '--label', 'non-reference: unit',
                               '--out', str(self.out()))

        self.assertEqual(status, 0)
        scenario = json.loads(self.out().read_text(encoding='utf-8'))['scenarios'][
            'hot-endpoint-phase-a']
        self.assertEqual(scenario['configuration'],
                         {'ratePerProjectPerSecond': 20, 'minClaimIntervalMs': 25})
        self.assertEqual(scenario['measuredRuns'],
                         [{'value': 4837.0, 'hotAttemptsPerSecond': 18.0,
                           'hotMostStartsInOneSecond': 21, 'd04': d04,
                           'laneCycleP99Ms': 321.4, 'healthyClaimToAttemptP99Ms': 263.0}])

    def test_raw_samples_of_the_full_artifact_stay_out_of_the_summary(self):
        drain = json.loads(json.dumps(DRAIN))
        for run in drain['runs']:
            run['rawSamples'] = [1.5, 2.5, 3.5]
        self.write('outbox-drain-10k.json', drain)

        status = self.run_main('--reports', str(self.reports), '--label', 'non-reference: unit',
                               '--out', str(self.out()), '--full-out', str(self.out('full.json')))

        self.assertEqual(status, 0)
        self.assertNotIn('rawSamples', self.out().read_text(encoding='utf-8'))
        full = json.loads(self.out('full.json').read_text(encoding='utf-8'))
        self.assertEqual(full['results']['outbox-drain-10k']['runs'][1]['rawSamples'],
                         [1.5, 2.5, 3.5])

    def test_same_sha_with_conflicting_tracked_changes_keeps_both_states(self):
        clean = {**DRAIN, 'benchmark': 'a-clean'}
        dirty = {**DRAIN, 'benchmark': 'b-dirty', 'environment': {
            **ENVIRONMENT, 'commit': {'sha': 'a' * 40,
                                      'trackedChanges': 'uncommitted changes present'}}}
        other = {**DRAIN, 'benchmark': 'c-other', 'environment': {
            **ENVIRONMENT, 'commit': {'sha': 'c' * 40, 'trackedChanges': 'none'}}}
        self.write('a-clean.json', clean)
        self.write('b-dirty.json', dirty)
        self.write('c-other.json', other)

        status = self.run_main('--reports', str(self.reports), '--label', 'non-reference: unit',
                               '--out', str(self.out()))

        self.assertEqual(status, 0)
        summary = json.loads(self.out().read_text(encoding='utf-8'))
        self.assertEqual(summary['commits'], [
            {'sha': 'a' * 40, 'trackedChanges': 'conflicting',
             'trackedChangesByScenario': {'a-clean': 'none',
                                          'b-dirty': 'uncommitted changes present'}},
            {'sha': 'c' * 40, 'trackedChanges': 'none'}])

    def test_render_puts_short_values_on_one_line_and_stays_valid_json(self):
        value = {'short': [1, 2, 3], 'long': ['x' * 80, 'y' * 80]}

        text = collect_results.render(value)

        self.assertIn('"short": [1, 2, 3]', text)
        self.assertEqual(json.loads(text), value)


if __name__ == '__main__':
    unittest.main()
