"""Unit tests for scripts/verify-docs-quickstart.py (docs/DEVELOPER_DOCS_PLAN.md step DD.3).

The pure helpers: the request samples' file names (equal to docs-site/src/reference/model.ts's), the
scenario against the repository's public projection and allowlist, the parsing of each language's
printed status and the verdict of a step (the named test of DD.3), the identifiers a response gives
the next steps, the toolchain images read from docs-site/scripts/run-samples.ts, the containers'
commands and trust settings (never an edited sample), the tour's seed and timestamp-shift SQL, the
screenshot checks and the report directory's bounds. The stack itself is exercised by running the
script.
"""
import importlib.util
import json
import re
import tempfile
import unittest
from pathlib import Path

SCRIPT = Path(__file__).with_name('verify-docs-quickstart.py')
_spec = importlib.util.spec_from_file_location('verify_docs_quickstart', SCRIPT)
harness = importlib.util.module_from_spec(_spec)
_spec.loader.exec_module(harness)

REPOSITORY = Path(__file__).resolve().parent.parent
SOURCES = json.loads((REPOSITORY / 'docs-site' / 'public-sources.json').read_text(encoding='utf-8'))


def projection_fixture():
    """The operations of the contract with their documented 2xx statuses, as the projection has them."""
    statuses = {'createEndpoint': ['201'], 'getEndpoint': ['200'], 'updateEndpoint': ['200'], 'listEndpoints': ['200'],
                'subscribeEndpoint': ['200', '201'], 'listEndpointSubscriptions': ['200'], 'sendEvent': ['202'],
                'getEvent': ['200'], 'listEventDeliveries': ['200'], 'listDeliveries': ['200'], 'getDelivery': ['200'],
                'listDeliveryAttempts': ['200'], 'listDeliveryCycles': ['200'], 'disableEndpoint': ['200'],
                'enableEndpoint': ['200'], 'rotateEndpointSecret': ['200'], 'replayDelivery': ['200', '202'],
                'unsubscribeEndpoint': ['204'], 'deleteEndpoint': ['204']}
    return {'paths': {f'/p{index}': {'get': {'operationId': operation, 'responses': {**{status: {} for status in codes}, '404': {}}}}
                      for index, (operation, codes) in enumerate(statuses.items())}}


class SampleScenarioTest(unittest.TestCase):

    # ==================== REQUIRED TEST (DD.3) ====================

    def test_givenRequestSample_whenRunAgainstStack_thenStatusAsDocumented(self):
        # Given: each language's printed output for a step of the scenario
        operations = harness.projection_operations(projection_fixture())
        outputs = {'curl': '{"id":"e1"}\nHOOKRELAY_HTTP_STATUS 201\n', 'node': '201 {"id":"e1"}', 'python': '201 {"id":"e1"}',
                   'go': '201 {"id":"e1"}', 'java': '201 {"id":"e1"}'}

        for language, output in outputs.items():
            with self.subTest(language=language):
                # When
                status, body = harness.parse_sample_output(language, output)

                # Then: the step's status, which its operation documents; the body for the next step
                self.assertEqual(harness.sample_verdict(language, 'createEndpoint', 201, operations['createEndpoint'], status), [])
                self.assertEqual(json.loads(body), {'id': 'e1'})

        # and a status other than the step's fails, as does a step expecting an undocumented status
        self.assertEqual(harness.sample_verdict('node', 'createEndpoint', 201, [201], 409),
                         ['node createEndpoint: got 409, the scenario expects 201'])
        self.assertEqual(harness.sample_verdict('node', 'deleteEndpoint', 200, [204], 200),
                         ['node deleteEndpoint: 200 is not a documented status ([204])'])

    def test_givenOutputWithoutStatus_whenParsed_thenNoStatusAndTheStepFails(self):
        # Given: a curl run without the curlrc's status line, and a crashed Java sample
        for language, output in (('curl', '{"id":"e1"}'), ('java', 'Exception in thread "main" java.net.ConnectException')):
            with self.subTest(language=language):
                # When
                status, _ = harness.parse_sample_output(language, output)

                # Then
                self.assertIsNone(status)
                self.assertEqual(harness.sample_verdict(language, 'getEvent', 200, [200], status), [f'{language} getEvent: printed no status'])

    def test_givenEmptyBodyOf204_whenParsed_thenStatusAndEmptyBody(self):
        # When / Then
        self.assertEqual(harness.parse_sample_output('go', '204 '), (204, ''))
        self.assertEqual(harness.parse_sample_output('curl', '\nHOOKRELAY_HTTP_STATUS 204\n'), (204, ''))

    # ==================== SCENARIO TESTS ====================

    def test_givenRepositoryProjectionAndAllowlist_whenScenarioChecked_thenEveryOperationRunAndPublished(self):
        # Given: the repository's projection when it is built, otherwise the fixture of the contract's operations
        built = REPOSITORY / 'docs-site' / 'build' / 'public-openapi.json'
        projection = json.loads(built.read_text(encoding='utf-8')) if built.is_file() else projection_fixture()

        # When
        problems = harness.scenario_problems(harness.projection_operations(projection), SOURCES['published'])

        # Then
        self.assertEqual(problems, [])

    def test_givenOperationOutsideScenario_whenScenarioChecked_thenFails(self):
        # Given: a new operation of the contract that the scenario does not run
        operations = dict(harness.projection_operations(projection_fixture()), purgeEndpoint=[204])

        # When
        problems = harness.scenario_problems(operations, SOURCES['published'])

        # Then
        self.assertIn('the scenario does not run purgeEndpoint', problems)

    def test_givenUnpublishedSample_whenScenarioChecked_thenFails(self):
        # Given
        published = [entry for entry in SOURCES['published'] if entry != 'docs-site/samples/go/requests/send_event.go']

        # When
        problems = harness.scenario_problems(harness.projection_operations(projection_fixture()), published)

        # Then
        self.assertIn('sendEvent has no published go sample (docs-site/samples/go/requests/send_event.go)', problems)

    def test_givenOperationIds_whenSamplePathsDerived_thenModelsNames(self):
        # When / Then: the names of docs-site/src/reference/model.ts samplePaths
        self.assertEqual(harness.sample_paths('listEndpointSubscriptions'), {
            'curl': 'docs-site/samples/curl/list-endpoint-subscriptions.sh',
            'node': 'docs-site/samples/node/requests/list-endpoint-subscriptions.mjs',
            'python': 'docs-site/samples/python/requests/list_endpoint_subscriptions.py',
            'go': 'docs-site/samples/go/requests/list_endpoint_subscriptions.go',
            'java': 'docs-site/samples/java/requests/ListEndpointSubscriptions.java'})

    def test_givenResponses_whenIdentifiersTaken_thenFromTheSamplesOwnOutput(self):
        # When / Then
        self.assertEqual(harness.identifiers_from('createEndpoint', '{"id":"e1","signingSecret":"x"}'), {'ENDPOINT_ID': 'e1'})
        self.assertEqual(harness.identifiers_from('sendEvent', '{"eventId":"v1"}'), {'EVENT_ID': 'v1'})
        page = json.dumps({'deliveries': [{'id': 'd1', 'endpointId': 'other'}, {'id': 'd2', 'endpointId': 'e1'}]})
        self.assertEqual(harness.identifiers_from('listEventDeliveries', page, 'e1'), {'DELIVERY_ID': 'd2'})
        with self.assertRaises(ValueError):
            harness.identifiers_from('listEventDeliveries', json.dumps({'deliveries': []}), 'e1')
        self.assertEqual(harness.identifiers_from('deleteEndpoint', ''), {})

    # ==================== CONTAINER TESTS ====================

    def test_givenRunSamplesSource_whenImagesRead_thenEveryToolchainPinnedByDigest(self):
        # When
        images = harness.toolchain_images((REPOSITORY / 'docs-site' / 'scripts' / 'run-samples.ts').read_text(encoding='utf-8'))

        # Then
        self.assertEqual(sorted(images), ['go', 'java', 'node', 'python'])
        for image in images.values():
            self.assertRegex(image, r'@sha256:[0-9a-f]{64}$')

    def test_givenImagesWithoutDigest_whenRead_thenRefused(self):
        # When / Then
        with self.assertRaises(ValueError):
            harness.toolchain_images("export const TOOLCHAIN_IMAGES = {\n  node: 'node:26',\n} as const;")

    def test_givenEachLanguage_whenContainerBuilt_thenSampleUnchangedAndTrustThroughEnvironment(self):
        # When
        commands = {language: harness.sample_container('caddy-1', '501:20', language, f'image-{language}',
                                                       harness.sample_paths('getEvent')[language], Path('/work'), Path('/work/sample.env'))
                    for language in harness.SAMPLE_LANGUAGES}

        # Then: the sample file runs as published, in Caddy's network namespace, without capabilities
        for language, command in commands.items():
            with self.subTest(language=language):
                self.assertEqual(command[:6], ['docker', 'run', '--rm', '--network', 'container:caddy-1', '--user'])
                self.assertIn('--cap-drop', command)
                self.assertIn('/work/hosts:/etc/hosts:ro', command)
                self.assertIn(f'{harness.SITE / "samples"}:/samples:ro', command)
                self.assertIn('--env-file', command)
                self.assertEqual(command[-1].split('/')[-1], harness.sample_paths('getEvent')[language].split('/')[-1])
                self.assertFalse(any('API_KEY=' in part for part in command), 'the key goes through the env file only')
        self.assertIn('NODE_EXTRA_CA_CERTS=/ca/caddy-root.crt', commands['node'])
        self.assertIn('SSL_CERT_FILE=/ca/caddy-root.crt', commands['python'])
        self.assertIn('SSL_CERT_FILE=/ca/caddy-root.crt', commands['go'])
        self.assertTrue(any('javax.net.ssl.trustStore=/ca/caddy-root.p12' in part for part in commands['java']))
        self.assertIn('/work/curl-home:/curl-home:ro', commands['curl'])

    def test_givenCurlrc_whenWritten_thenCaAndStatusLineOnly(self):
        # When
        text = harness.curlrc()

        # Then
        self.assertEqual(text, 'cacert = "/ca/caddy-root.crt"\nwrite-out = "\\nHOOKRELAY_HTTP_STATUS %{http_code}\\n"\n')


class TourTest(unittest.TestCase):

    def test_givenTourUser_whenSeedSqlBuilt_thenFixedTimesAndOnlyKeyHashes(self):
        # Given
        keys = [('a1d3c5e7-1111-4b2c-8d3e-5f6a7b8c9d01', 'Order service', 'ordersvc0001', 'hr_live_ordersvc0001_' + 'k' * 43)]
        user = '11111111-2222-4333-8444-555555555555'

        # When
        sql = harness.tour_seed_sql(user, keys)

        # Then: one transaction, the key's SHA-256 only, every time relative to the tour's fixed time
        self.assertTrue(sql.startswith('BEGIN;') and sql.rstrip().endswith('COMMIT;'))
        self.assertNotIn('k' * 43, sql)
        self.assertIn(harness.hashlib.sha256(keys[0][3].encode()).hexdigest(), sql)
        self.assertNotIn('now()', sql)
        self.assertEqual(sql.count(f"timestamptz '{harness.TOUR_TIME}'"), len(re.findall(r'timestamptz', sql)))
        self.assertIn("'Northwind Retail'", sql)
        self.assertNotRegex(sql, r'@(?!example\.test)')

    def test_givenTourSeed_whenBuiltTwice_thenIdenticalAuditIds(self):
        # When / Then: the audit rows' identifiers are derived, not random
        user = '11111111-2222-4333-8444-555555555555'
        keys = [(key_id, name, prefix, f'hr_live_{prefix}_' + 'x' * 43) for key_id, name, prefix in harness.TOUR['keys']]
        ids = lambda sql: re.findall(r"\('([0-9a-f-]{36})', '" + harness.TOUR['organizationId'], sql)  # noqa: E731
        self.assertEqual(ids(harness.tour_seed_sql(user, keys)), ids(harness.tour_seed_sql(user, keys)))

    def test_givenProject_whenShiftSqlBuilt_thenEveryShiftedTableAndSubscriptionsThroughEndpoints(self):
        # When
        sql = harness.tour_shift_sql(harness.TOUR['projectId'])

        # Then
        for table in harness.TOUR_SHIFTED_TABLES:
            self.assertIn(f"'{table}'", sql)
        self.assertIn("endpoint_id IN (SELECT id FROM endpoints WHERE project_id = $2)", sql)
        self.assertNotIn('organization_audit_events', sql)

    def test_givenScreenshots_whenChecked_thenMissingNonPngAndOversizedFail(self):
        # Given
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            (root / 'one.png').write_bytes(b'\x89PNG\r\n\x1a\n' + b'0' * 10)
            (root / 'two.png').write_bytes(b'GIF89a')
            (root / 'big.png').write_bytes(b'\x89PNG\r\n\x1a\n' + b'0' * 300)

            # When
            problems = harness.screenshot_problems(root, ('one', 'two', 'big', 'gone'), max_bytes=100)

        # Then
        self.assertEqual(problems, ['two.png is not a PNG', 'big.png has 308 bytes, more than 100', 'gone.png was not captured'])


class PlaywrightCommandTest(unittest.TestCase):

    def test_givenPhase_whenCommandBuilt_thenRepositoryReadOnlyAndNoSecretInArguments(self):
        # When
        command = harness.playwright_command('caddy-1', '501:20', Path('/modules'), Path('/state'), Path('/log'), Path('/out'),
                                             'quickstart', '@quickstart', 'mcr.microsoft.com/playwright:v1.65.2-noble@sha256:' + '0' * 64,
                                             'run-playwright-quickstart')

        # Then
        self.assertIn(f'{harness.ROOT}:/repo:ro', command)
        self.assertIn('/modules:/repo/docs-site/node_modules:ro', command)
        self.assertIn('/log:/e2e-receiver:ro', command)
        self.assertEqual(command[command.index('--network') + 1], 'container:caddy-1')
        self.assertEqual(command[-2:], ['--grep', '@quickstart'])
        self.assertFalse([part for part in command if re.search(r'PASSWORD=|hr_live_|whsec_', part)])


if __name__ == '__main__':
    unittest.main()
