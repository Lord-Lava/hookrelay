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
import os
import re
import signal
import subprocess
import tempfile
import time
import types
import unittest
from contextlib import redirect_stdout
from io import StringIO
from pathlib import Path
from unittest import mock

SCRIPT = Path(__file__).with_name('verify-docs-quickstart.py')
_spec = importlib.util.spec_from_file_location('verify_docs_quickstart', SCRIPT)
harness = importlib.util.module_from_spec(_spec)
_spec.loader.exec_module(harness)

REPOSITORY = Path(__file__).resolve().parent.parent
SOURCES = json.loads((REPOSITORY / 'docs-site' / 'public-sources.json').read_text(encoding='utf-8'))
VDE = harness.load('verify_dashboard_e2e_for_tests', 'verify-dashboard-e2e.py')
WORKFLOWS = harness.load('test_ci_cache_workflows_reader', 'test_ci_cache_workflows.py')
# The bodies the samples' steps take their identifiers from (identifiers_from).
BODIES = {'createEndpoint': '{"id":"e1"}', 'sendEvent': '{"eventId":"v1"}',
          'listEventDeliveries': '{"deliveries":[{"id":"d1","endpointId":"e1"}]}'}


def sample_output(language, status, body):
    """What a sample prints: curl the body and the curlrc's status line, the others the status first."""
    return f'{body}\n{harness.CURL_STATUS_MARKER} {status}\n' if language == 'curl' else f'{status} {body}'


class FakeDocker:
    """The docker CLI for Run.run_language: each sample prints its scenario step's status, unless
    `overrides` gives an operation (status, exit status) or 'timeout'; every call is recorded."""

    def __init__(self, language, overrides=None):
        self.language, self.overrides, self.calls = language, overrides or {}, []
        self.steps = {harness.sample_paths(operation)[language].split('/')[-1]: (operation, status)
                      for operation, status in harness.SCENARIO}

    def __call__(self, command, **_):
        self.calls.append(command)
        if command[:3] == ['docker', 'rm', '-f']:
            return subprocess.CompletedProcess(command, 0, '', '')
        operation, status = self.steps[command[-1].split('/')[-1]]
        behaviour = self.overrides.get(operation)
        if behaviour == 'timeout':
            raise subprocess.TimeoutExpired(command, 600)
        status, exit_status = behaviour or (status, 0)
        return subprocess.CompletedProcess(command, exit_status, sample_output(self.language, status, BODIES.get(operation, '{}')), '')

    def names(self):
        """(the containers run, the containers removed)."""
        run = [command[command.index('--name') + 1] for command in self.calls if command[:2] == ['docker', 'run']]
        return run, [command[3] for command in self.calls if command[:3] == ['docker', 'rm', '-f']]


def scenario_run():
    """A Run with only what run_language reads: the project's name, Caddy's container, the user, the
    API host, the redaction, and a delivery that is dead-lettered at once."""
    run = object.__new__(harness.Run)
    run.vde, run.sensitive, run.project, run.caddy, run.uid_gid = VDE, {}, 'docs-test', 'caddy-1', '501:20'
    run.vcp = types.SimpleNamespace(API_HOST='api.localhost')
    run.wait_dead_lettered = lambda api_key, values: True
    return run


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
        # Given: the stack's docker CLI, each sample printing its step's documented status
        operations = harness.projection_operations(projection_fixture())
        for language in harness.SAMPLE_LANGUAGES:
            with self.subTest(language=language), tempfile.TemporaryDirectory() as work:
                docker = FakeDocker(language)

                # When: the scenario's loop runs the language's samples one after another
                ran, problems = scenario_run().run_language(language, f'image-{language}', operations, Path(work), 'test-key', run=docker)

                # Then: every step ran with the status its operation documents, each in a named
                # container that was removed afterwards, and no environment file is left
                self.assertEqual((ran, problems), (len(harness.SCENARIO), []))
                started, removed = docker.names()
                self.assertEqual(started, [f'docs-test-sample-{language}-{index}' for index in range(len(harness.SCENARIO))])
                self.assertEqual(removed, started)
                self.assertEqual(list(Path(work).iterdir()), [])

        # and a status other than the step's fails, as does a step expecting an undocumented status
        self.assertEqual(harness.sample_verdict('node', 'createEndpoint', 201, [201], 409),
                         ['node createEndpoint: got 409, the scenario expects 201'])
        self.assertEqual(harness.sample_verdict('node', 'deleteEndpoint', 200, [204], 200),
                         ['node deleteEndpoint: 200 is not a documented status ([204])'])

    def test_givenSampleExitingNonZeroAfterA2xx_whenRun_thenTheStepFails(self):
        # Given: a sample that printed 201 but exited 1
        docker = FakeDocker('node', {'createEndpoint': (201, 1)})
        with tempfile.TemporaryDirectory() as work:
            # When
            ran, problems = scenario_run().run_language('node', 'image-node', harness.projection_operations(projection_fixture()),
                                                        Path(work), 'test-key', run=docker)

        # Then: the run stops at that step
        self.assertEqual((ran, problems), (1, ['node createEndpoint: exited 1 after HTTP 201']))

    def test_givenSampleTimingOut_whenRun_thenItsContainerIsRemovedAndTheStepFails(self):
        # Given
        docker = FakeDocker('java', {'getEndpoint': 'timeout'})
        with tempfile.TemporaryDirectory() as work:
            # When
            ran, problems = scenario_run().run_language('java', 'image-java', harness.projection_operations(projection_fixture()),
                                                        Path(work), 'test-key', run=docker)

            # Then: the container, which may still hold the key in its environment, is removed too
            self.assertEqual(list(Path(work).iterdir()), [])
        self.assertEqual((ran, problems), (2, ['java getEndpoint: no result within 600 s']))
        started, removed = docker.names()
        self.assertEqual(removed, started)
        self.assertEqual(len(started), 2)

    def test_givenRootOrAUser_whenContainerUserChosen_thenRootRunsAsNobody(self):
        # When / Then: under sudo the harness runs as root; its containers then run as 65534, as the receiver does
        self.assertEqual(harness.container_user(0, 0), '65534:65534')
        self.assertEqual(harness.container_user(501, 20), '501:20')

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
                                                       harness.sample_paths('getEvent')[language], Path('/work'), Path('/work/sample.env'),
                                                       f'docs-test-sample-{language}-7')
                    for language in harness.SAMPLE_LANGUAGES}

        # Then: the sample file runs as published, in Caddy's network namespace, without capabilities
        for language, command in commands.items():
            with self.subTest(language=language):
                self.assertEqual(command[:6], ['docker', 'run', '--rm', '--network', 'container:caddy-1', '--user'])
                self.assertIn('--cap-drop', command)
                self.assertIn('/work/hosts:/etc/hosts:ro', command)
                self.assertIn(f'{harness.SITE / "samples"}:/samples:ro', command)
                self.assertIn('--env-file', command)
                self.assertEqual(command[command.index('--name') + 1], f'docs-test-sample-{language}-7')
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

    def test_givenScreenshots_whenChecked_thenMissingNonPngOversizedAndTooMuchTogetherFail(self):
        # Given
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            (root / 'one.png').write_bytes(b'\x89PNG\r\n\x1a\n' + b'0' * 10)
            (root / 'two.png').write_bytes(b'GIF89a')
            (root / 'big.png').write_bytes(b'\x89PNG\r\n\x1a\n' + b'0' * 300)

            # When
            problems = harness.screenshot_problems(root, ('one', 'two', 'big', 'gone'), max_bytes=100, total_bytes=300)

        # Then
        self.assertEqual(problems, ['two.png is not a PNG', 'big.png has 308 bytes, more than 100', 'gone.png was not captured',
                                    'the screens have 332 bytes together, more than 300'])

    def test_givenTourSpec_whenRead_thenNoColourSchemeEmulatedAndEveryCaptureAssertsTheDefaultDarkTheme(self):
        # Given: the dashboard takes its theme from the theme cookie, dark without one (maintainer
        # decision 105), so the tour must neither emulate a colour scheme nor set that cookie
        source = (REPOSITORY / 'docs-site' / 'e2e-quickstart' / 'tour.spec.ts').read_text(encoding='utf-8')

        # When: the capture function, up to its closing brace in column 0 (the formatter's layout)
        capture = re.search(r'async function capture\(.*?\n}\n', source, re.S)

        # Then: every screenshot is taken by it, after the page is asserted to render the dark theme
        self.assertFalse('colorScheme' in source, 'tour.spec.ts emulates a colour scheme')
        self.assertFalse('hr_theme' in source or 'addCookies' in source, 'tour.spec.ts sets a cookie')
        self.assertIsNotNone(capture, 'tour.spec.ts has a capture function')
        body = capture.group(0)
        self.assertEqual(source.count('page.screenshot('), body.count('page.screenshot('), 'every screenshot goes through capture()')
        for assertion in ("toHaveAttribute('data-theme', 'dark')", "toHaveCSS('color-scheme', 'dark')"):
            self.assertIn(assertion, body)
            self.assertLess(body.index(assertion), body.index('page.screenshot('))


class MarketingTest(unittest.TestCase):

    CAPTURES = json.loads((harness.MARKETING_DIR / 'captures.json').read_text(encoding='utf-8'))['captures']

    # ==================== SEED TESTS ====================

    def test_givenMarketingSeed_whenShifted_thenByTheTimeSinceTheFrozenClockSoARetryStaysDue(self):
        # When
        sql = harness.tour_shift_sql('project', now=True)

        # Then
        self.assertIn(f"clock_timestamp() - timestamptz '{harness.TOUR_TIME}'", sql)
        self.assertNotIn('max(created_at)', sql)

    def test_givenEventsAndEndpoints_whenSpread_thenEachMovesWithItsRowsByItsOwnMinutes(self):
        # When
        sql = harness.marketing_spread_sql(['endpoint-0', 'endpoint-1'], [('event-0', 0), ('event-1', 42)])

        # Then: an event with its deliveries, cycles and attempts; an endpoint to the day of its audit row
        for table in ('events', 'deliveries', 'delivery_cycles', 'delivery_attempts'):
            self.assertRegex(sql, rf"\('{table}', \$q\$[^$]*'event-1'::uuid\)?\$q\$, 42\)")
        self.assertIn("('endpoints', $q$id = 'endpoint-0'::uuid$q$, 4320)", sql)
        self.assertIn("('endpoint_subscriptions', $q$endpoint_id = 'endpoint-1'::uuid$q$, 2880)", sql)
        audit = harness.tour_endpoint_audit_sql('user', ['endpoint-0', 'endpoint-1'])
        self.assertLess(audit.index("interval '3 days'"), audit.index("interval '2 days'"))

    def test_givenMarketingData_whenRead_thenSyntheticAndTheToursFirst(self):
        # Then: the documentation's data set, extended; only reserved names
        self.assertEqual(harness.MARKETING_ENDPOINTS[:2], harness.TOUR_ENDPOINTS)
        self.assertEqual(sorted(event[2] for event in harness.MARKETING_EVENTS), [event[2] for event in harness.MARKETING_EVENTS])
        self.assertNotIn('@', json.dumps(harness.MARKETING_EVENTS))

    # ==================== CAPTURE LIST TESTS ====================

    def test_givenCaptureList_whenRead_thenEveryScreenIsADashboardPageAndNoneShowsASignInOrASecret(self):
        # Given
        dashboard = REPOSITORY / 'frontend' / 'src' / 'app' / '(dashboard)'
        pages = {re.sub(r'\[\w+\]', '{}', f'/{page.parent.relative_to(dashboard)}') for page in dashboard.rglob('page.tsx')}

        # When / Then
        self.assertEqual(len({capture['id'] for capture in self.CAPTURES}), len(self.CAPTURES))
        for capture in self.CAPTURES:
            with self.subTest(capture['id']):
                self.assertIn(re.sub(r'\{\w+\}', '{}', capture['route']), pages)
                self.assertNotIn(capture['route'], ('/verify-email', '/account'))
                self.assertNotIn('secret', json.dumps(capture).lower())

    def test_givenMarketingSpec_whenRead_thenTheDocumentIsSearchedForRealValuesBeforeEveryScreenshot(self):
        # Given
        source = (REPOSITORY / 'docs-site' / 'e2e-quickstart' / 'marketing.spec.ts').read_text(encoding='utf-8')

        # Then: one place takes screenshots, after the search and the theme's assertion, on a frozen clock
        self.assertEqual(source.count('page.screenshot('), 1)
        for before in ('realShapes(await page.content())', "toHaveAttribute('data-theme', theme)", 'page.clock.setFixedTime'):
            self.assertLess(source.index(before), source.index('page.screenshot('))
        self.assertNotIn('mask', source)

    # ==================== MANIFEST TESTS ====================

    def test_givenCaptures_whenManifestWritten_thenEachImageHasItsSizeAndHash(self):
        # Given
        with tempfile.TemporaryDirectory() as directory:
            for density, side in (('1x', 1), ('2x', 2)):
                (Path(directory) / f'one-dark-desktop-{density}.png').write_bytes(rgb_png([[(1, 2, 3)] * side] * side))
            measured = {'browser': 'chromium 1', 'captures': [{'id': 'one', 'theme': 'dark', 'file': 'one-dark-desktop'}]}

            # When
            manifest = harness.marketing_manifest(measured, directory, {'dashboardCommit': 'c', 'release': None}, '2026-12-27', 'b')
            expected = harness.hashlib.sha256((Path(directory) / 'one-dark-desktop-2x.png').read_bytes()).hexdigest()

        # Then
        files = manifest['captures'][0]['files']
        self.assertEqual((files['2x']['width'], files['2x']['height'], files['2x']['sha256']), (2, 2, expected))
        self.assertNotIn('file', manifest['captures'][0])
        self.assertEqual((manifest['release'], manifest['brandHash'], manifest['acceleratedRetries']), (None, 'b', False))

    def test_givenEarlierRun_whenReplaced_thenOnlyTheImagesOfItsManifestRemoved(self):
        # Given
        with tempfile.TemporaryDirectory() as directory:
            for name in ('old-1x.png', 'other.png'):
                (Path(directory) / name).write_bytes(b'x')
            (Path(directory) / 'manifest.json').write_text(json.dumps({'captures': [{'files': {'1x': {'file': 'old-1x.png'}}}]}))

            # When
            harness.remove_earlier_images(directory)

            # Then
            self.assertEqual(sorted(path.name for path in Path(directory).iterdir()), ['manifest.json', 'other.png'])

    def test_givenSources_whenComparedWithTheNewestTag_thenReleaseOnlyWhenUnchanged(self):
        # Given
        def git(tag, changed=0, status=''):
            answers = {'rev-parse': (0, 'abc\n'), 'describe': (0, tag + '\n'), 'diff': (changed, ''), 'status': (0, status)}
            return lambda command, **_: subprocess.CompletedProcess(command, *answers[command[3]])

        # When / Then
        self.assertEqual(harness.dashboard_source(['abc', 'abc'], run=git('v1.2.3')), {'dashboardCommit': 'abc', 'release': 'v1.2.3'})
        for name, run in (('changed', git('v1.2.3', changed=1)), ('untracked', git('v1.2.3', status='?? frontend/src/x')),
                          ('no tag', git('')), ('candidate', git('v1.2.3-rc1'))):
            with self.subTest(name):
                self.assertIsNone(harness.dashboard_source(['abc', 'abc'], run=run)['release'])
        # an image without a revision label, or built from another commit
        for revisions in (['', 'abc'], ['abc', 'def']):
            self.assertIsNone(harness.dashboard_source(revisions, run=git('v1.2.3'))['release'])

    def test_givenMarketingSite_whenItsBrandFilesRead_thenTheSameAsTheHarnesss(self):
        # Then: both sides hash the same files in the same order
        source = (REPOSITORY / 'marketing-site' / 'src' / 'content' / 'screenshots.ts').read_text(encoding='utf-8')
        listed = re.search(r'BRAND_OUTPUTS = \[(.*?)\]', source).group(1)
        self.assertEqual(tuple(re.findall(r"'([^']+)'", listed)), harness.BRAND_OUTPUTS)

    # ==================== WORKFLOW TESTS ====================

    def test_givenCaptureWorkflow_whenRead_thenByHandOnlyReadOnlyAndRequiredByNothing(self):
        # Given
        text = (REPOSITORY / '.github' / 'workflows' / 'marketing-screenshots.yml').read_text(encoding='utf-8')

        # Then
        self.assertEqual(workflow_problems(text), [])
        self.assertEqual(isolation_problems(job(text, 'capture')), [])
        self.assertRegex(text, r'\non:\n  workflow_dispatch:\npermissions:')
        for image in ('hookrelay-review:local backend', 'hookrelay-frontend:local frontend'):
            self.assertIn(f'--build-arg VCS_REF="$GITHUB_SHA" -t {image}', text)
        self.assertIn('run: exec python3 scripts/verify-docs-quickstart.py --image', text)
        for workflow in ('verify.yml', 'nightly.yml', 'release.yml'):
            self.assertNotIn('marketing-screenshots', (REPOSITORY / '.github' / 'workflows' / workflow).read_text(encoding='utf-8'))


def rgb_png(rows, alpha=None):
    """An 8-bit RGB PNG (RGBA with `alpha`) of rows of (r, g, b) tuples, row y using filter type y % 5,
    as a screenshot encoder may choose them."""
    channels = 3 if alpha is None else 4
    raw, previous = b'', bytes(len(rows[0]) * channels)
    for y, row in enumerate(rows):
        line = bytes(value for pixel in row for value in (pixel if alpha is None else (*pixel, alpha)))
        method, filtered = y % 5, bytearray()
        for x, value in enumerate(line):
            left = line[x - channels] if x >= channels else 0
            up, corner = previous[x], previous[x - channels] if x >= channels else 0
            estimate = left + up - corner
            paeth = min((abs(estimate - left), 0, left), (abs(estimate - up), 1, up), (abs(estimate - corner), 2, corner))[2]
            filtered.append((value - (0, left, up, (left + up) >> 1, paeth)[method]) & 0xFF)
        raw += bytes([method]) + bytes(filtered)
        previous = line
    header = harness.struct.pack('>IIBBBBB', len(rows[0]), len(rows), 8, 2 if alpha is None else 6, 0, 0, 0)
    return (harness.PNG_SIGNATURE + harness.png_chunk(b'IHDR', header)
            + harness.png_chunk(b'IDAT', harness.zlib.compress(raw)) + harness.png_chunk(b'IEND', b''))


def chunks(data):
    """The (type, data) chunks of a PNG."""
    found, offset = [], len(harness.PNG_SIGNATURE)
    while offset < len(data):
        length, kind = harness.struct.unpack('>I4s', data[offset:offset + 8])
        found.append((kind, data[offset + 8:offset + 8 + length]))
        offset += 12 + length
    return found


def indices(indexed):
    """The palette and the rows of palette indices of an indexed PNG written with filter type 0."""
    parts = dict(chunks(indexed))
    width = harness.struct.unpack('>I', parts[b'IHDR'][:4])[0]
    raw = harness.zlib.decompress(parts[b'IDAT'])
    palette = [parts[b'PLTE'][position:position + 3] for position in range(0, len(parts[b'PLTE']), 3)]
    return palette, [list(raw[start + 1:start + 1 + width]) for start in range(0, len(raw), width + 1)]


class IndexedPngTest(unittest.TestCase):

    def test_givenScreenshotWithFewColours_whenIndexed_thenSamePixelsAndPixelChunksOnly(self):
        # Given: three colours over rows of every filter type
        colours = [(255, 255, 255), (79, 70, 229), (17, 24, 39)]
        rows = [[colours[(x * y + x) % 3] for x in range(24)] for y in range(10)]

        # When
        indexed = harness.indexed_png(rgb_png(rows))

        # Then: an indexed PNG (colour type 3) of the same pixels, with the pixel chunks only
        self.assertEqual([kind for kind, _ in chunks(indexed)], [b'IHDR', b'PLTE', b'IDAT', b'IEND'])
        self.assertEqual(dict(chunks(indexed))[b'IHDR'][9], 3)
        palette, rows_of_indices = indices(indexed)
        self.assertEqual(len(palette), 3)
        self.assertEqual([[palette[value] for value in row] for row in rows_of_indices], [[bytes(pixel) for pixel in row] for row in rows])

    def test_givenMoreColoursThanThePalette_whenIndexed_thenRareColoursTakeTheirNearest(self):
        # Given: white, black and one near-white pixel, indexed to two colours
        rows = [[(255, 255, 255)] * 6, [(0, 0, 0)] * 5 + [(250, 250, 250)]]

        # When
        palette, rows_of_indices = indices(harness.indexed_png(rgb_png(rows), colours=2))

        # Then: the two frequent colours, and the near-white pixel drawn white
        self.assertEqual(palette, [b'\xff\xff\xff', b'\x00\x00\x00'])
        self.assertEqual(rows_of_indices, [[0] * 6, [1] * 5 + [0]])

    def test_givenOpaqueRgba_whenRead_thenItsRgbPixels(self):
        # When / Then
        self.assertEqual(harness.png_pixels(rgb_png([[(1, 2, 3), (4, 5, 6)]], alpha=255)), (2, 1, [[b'\x01\x02\x03', b'\x04\x05\x06']]))

    def test_givenTranslucentPixelsOrAnotherFormat_whenIndexed_thenRefused(self):
        for data in (rgb_png([[(1, 2, 3), (4, 5, 6)]], alpha=128), b'GIF89a'):
            with self.subTest(data=data[:8]), self.assertRaises(ValueError):
                harness.indexed_png(data)

    def test_givenScreenshot_whenIndexedTwice_thenIdenticalBytes(self):
        # Given
        rows = [[((x * 37) % 256, (y * 91) % 256, (x + y) % 256) for x in range(40)] for y in range(12)]

        # When / Then: a regenerated screenshot changes only when its pixels do
        self.assertEqual(harness.indexed_png(rgb_png(rows), colours=16), harness.indexed_png(rgb_png(rows), colours=16))


class ReportRedactionTest(unittest.TestCase):

    def test_givenReportsHoldingSecrets_whenRedacted_thenEveryTextFileRewrittenAndImagesKept(self):
        # Given: a password as written and percent-encoded, a key in a failed test's page snapshot, a screenshot
        password = 'Zx9-q' + 'Lw2' * 6
        key = 'hr_live_' + 'a' * 12 + '_' + 'b' * 43
        image = harness.PNG_SIGNATURE + b'IDAT'
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            (root / 'quickstart' / 'test-results' / 'x').mkdir(parents=True)
            (root / 'tour' / 'screens').mkdir(parents=True)
            (root / 'quickstart' / 'junit.xml').write_text(f'<failure>password={password} %2F{password.replace("-", "%2D")}</failure>')
            (root / 'quickstart' / 'test-results' / 'x' / 'error-context.md').write_text(f'- code: {key}\n')
            (root / 'tour' / 'screens' / 'api-keys.png').write_bytes(image)

            # When
            rewritten = harness.redact_reports(root, [password])

            # Then
            self.assertEqual(sorted(path.name for path in rewritten), ['error-context.md', 'junit.xml'])
            texts = [path.read_text() for path in root.rglob('*') if path.is_file() and path.suffix != '.png']
            self.assertFalse([text for text in texts if password in text or key in text], 'a secret is left in a report')
            self.assertEqual((root / 'tour' / 'screens' / 'api-keys.png').read_bytes(), image)


    def test_givenRunReports_whenFinished_thenRedactedAndOnlyThenMarked(self):
        # Given
        key = 'hr_live_' + 'c' * 12 + '_' + 'd' * 43
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            (root / 'quickstart').mkdir()
            (root / 'quickstart' / 'junit.xml').write_text(f'<failure>{key}</failure>')

            # When
            harness.finish_reports(root, [], VDE)

            # Then: the upload's condition, the marker, exists only after the redaction
            self.assertNotIn(key, (root / 'quickstart' / 'junit.xml').read_text())
            self.assertTrue((root / harness.REDACTED_MARKER).is_file())

    def test_givenPhaseWritingASnapshotWithASecret_whenThePhaseEnds_thenItsReportsAreRedactedAtOnce(self):
        # Given: a Playwright phase whose failed test wrote the API key it recorded into its page snapshot
        password = 'Zx9-q' + 'Mn4' * 6
        with tempfile.TemporaryDirectory() as directory:
            run = scenario_run()
            run.report_dir, run.state = Path(directory) / 'reports', Path(directory) / 'state'
            run.state.mkdir()
            run.node_modules, run.receiver_log = Path(directory), Path(directory) / 'log'
            run.args = types.SimpleNamespace(playwright_image='mcr.microsoft.com/playwright:v1.65.2-noble@sha256:' + '0' * 64)

            def playwright(command, name, values, timeout):
                (run.state / 'created-secrets.txt').write_text(password + '\n')
                snapshot = run.report_dir / 'quickstart' / 'test-results' / 'x'
                snapshot.mkdir(parents=True)
                (snapshot / 'error-context.md').write_text(f'- textbox "Password": {password}\n')
                (run.report_dir / 'quickstart' / 'junit.xml').write_text('<testsuites><testsuite><testcase name="t"/></testsuite></testsuites>')
                return 0

            run.vde = types.SimpleNamespace(run_playwright=playwright, redact_report=VDE.redact_report,
                                            redact_output=VDE.redact_output, encoded_forms=VDE.encoded_forms)

            # When
            passed, _ = run.playwright('quickstart', '@quickstart', 1)

            # Then: before anything else runs, the snapshot no longer holds the password
            self.assertTrue(passed)
            snapshot = (run.report_dir / 'quickstart' / 'test-results' / 'x' / 'error-context.md').read_text()
            self.assertNotIn(password, snapshot)

    def test_givenTermination_whenSignalled_thenRaisedSoTheCleanupRuns(self):
        # Given
        previous = signal.getsignal(signal.SIGTERM)
        try:
            harness.interrupt_on_sigterm()

            # When / Then: SIGTERM (a cancelled or timed-out job) unwinds through the run's finally block
            with self.assertRaises(KeyboardInterrupt):
                os.kill(os.getpid(), signal.SIGTERM)
                time.sleep(5)
        finally:
            signal.signal(signal.SIGTERM, previous)


def cleanup_run(directory, compose=None):
    """A Run with only what its cleanup reads, and the list of the teardowns it made (each with the
    SIGTERM and SIGINT handlers in force at the time)."""
    run = object.__new__(harness.Run)
    run.report_dir, run.state = directory / 'reports', directory / 'state'
    run.report_dir.mkdir()
    run.state.mkdir()
    run.sensitive, run.project = {}, 'docs-test'
    teardowns = []

    def teardown(live, project):
        teardowns.append((signal.getsignal(signal.SIGTERM), signal.getsignal(signal.SIGINT)))
        return True

    run.vde = types.SimpleNamespace(teardown=teardown, redact_output=VDE.redact_output, encoded_forms=VDE.encoded_forms)
    run.live = types.SimpleNamespace(compose=compose or (lambda *arguments, **options: subprocess.CompletedProcess([], 0, 'log line\n', '')))
    return run, teardowns


def stack_run(temp):
    """A Run with the dashboard harness's real modules and only what prepare_stack reads; the TLS
    material is recorded instead of generated, and Docker's networks are none."""
    run = object.__new__(harness.Run)
    run.vde, run.temp, run.sensitive = VDE, temp, {}
    run.vcp = VDE.load_verify_compose_prod()
    run.helpers = run.vcp.load_compose_helpers()
    run.helpers.RECEIVER_HOST = harness.RECEIVER_HOST
    (temp / 'secrets').mkdir()
    generated = []

    def generate_tls_material(directory, extra_hosts=()):
        generated.append((directory, tuple(extra_hosts)))
        return {'cert': directory / 'receiver.crt', 'key': directory / 'receiver.key', 'truststore': directory / 'truststore.p12',
                'leaves': {host: {'cert': directory / f'{host}.crt', 'key': directory / f'{host}.key'} for host in extra_hosts}}

    run.helpers.generate_tls_material = generate_tls_material
    run.helpers.docker_network_subnets = dict
    return run, generated


class StackTest(unittest.TestCase):

    # ==================== EMAIL PROVIDER (docs/EMAIL_PLAN.md E3, CFG-21) ====================

    def test_givenEmailEnabledStack_whenPrepared_thenFakeProviderAndEmailOverlayJoinItOnOneCa(self):
        # Given: the harness's stack, whose environment file enables email (smoke_env_file), as the
        # console requires under prod
        with tempfile.TemporaryDirectory() as scratch:
            run, generated = stack_run(Path(scratch))
            vcp = run.vcp

            # When
            files, services = run.prepare_stack()

            # Then: compose.email.yml mounts the backend's key and the fake answers as api.resend.com,
            # in the dashboard harness's order, with one CA whose trust store both overrides mount
            receiver, fake = Path(files[-1]), Path(files[-2])
            self.assertEqual([vcp.COMPOSE_FILE, vcp.SMOKE_FILE, vcp.ALERT_PRIVATE_FILE, vcp.EMAIL_FILE], files[:4])
            self.assertEqual(6, len(files))
            self.assertEqual((*vcp.ADDRESSES, VDE.RECEIVER_SERVICE, vcp.FAKE_RESEND_SERVICE), services)
            self.assertEqual([(Path(scratch) / 'tls', (vcp.RESEND_HOST,))], generated)
            backends = [json.loads(path.read_text())['services']['backend'] for path in (receiver, fake)]
            self.assertEqual(backends[0]['environment']['JAVA_TOOL_OPTIONS'], backends[1]['environment']['JAVA_TOOL_OPTIONS'])
            self.assertEqual(backends[0]['volumes'], backends[1]['volumes'])
            provider = json.loads(fake.read_text())['services'][vcp.FAKE_RESEND_SERVICE]
            self.assertEqual({'aliases': [vcp.RESEND_HOST]}, provider['networks'][vcp.FAKE_RESEND_NETWORK])
            self.assertTrue(run.mailbox.is_dir())

    def test_givenEmailedToken_whenMailboxRecorded_thenTheLogLeakCheckLooksForIt(self):
        # Given: a delivered message carrying an invitation token, and one without any
        with tempfile.TemporaryDirectory() as scratch:
            run, _ = stack_run(Path(scratch))
            run.mailbox = Path(scratch) / 'mailbox'
            run.mailbox.mkdir()
            token = 'hri_' + 'A' * 43
            (run.mailbox / '1.json').write_text(json.dumps({'text': f'accept: #token={token}', 'receivedAt': '1'}))
            (run.mailbox / '2.json').write_text(json.dumps({'text': 'Signing secret rotated', 'receivedAt': '2'}))

            # When
            run.record_emailed_tokens()

            # Then
            self.assertEqual([token], list(run.sensitive.values()))


class CleanupTest(unittest.TestCase):
    REPORT = types.SimpleNamespace(not_verified=lambda: None)

    def setUp(self):
        self.handlers = signal.getsignal(signal.SIGTERM), signal.getsignal(signal.SIGINT)
        self.directory = tempfile.TemporaryDirectory()
        self.addCleanup(self.directory.cleanup)

    def tearDown(self):
        signal.signal(signal.SIGTERM, self.handlers[0])
        signal.signal(signal.SIGINT, self.handlers[1])

    def test_givenLogTailTimingOut_whenCleanedUp_thenStackRemovedAndRunFailed(self):
        # Given: a failed run whose log tail times out
        def compose(*arguments, **options):
            raise subprocess.TimeoutExpired(['docker', 'compose', 'logs'], 120)

        run, teardowns = cleanup_run(Path(self.directory.name), compose)

        # When
        with redirect_stdout(StringIO()):
            failed = run.cleanup(True, self.REPORT)

        # Then
        self.assertTrue(failed)
        self.assertEqual(len(teardowns), 1)
        self.assertTrue((run.report_dir / harness.REDACTED_MARKER).is_file())

    def test_givenRedactionFailing_whenCleanedUp_thenStackRemovedAndRunFailed(self):
        # Given
        run, teardowns = cleanup_run(Path(self.directory.name))

        # When
        with mock.patch.object(harness, 'finish_reports', side_effect=OSError('read-only file system')), redirect_stdout(StringIO()):
            failed = run.cleanup(False, self.REPORT)

        # Then: the run fails, and its reports, never marked, are not uploaded
        self.assertTrue(failed)
        self.assertEqual(len(teardowns), 1)
        self.assertFalse((run.report_dir / harness.REDACTED_MARKER).exists())

    def test_givenInterruptDuringCleanup_whenCleanedUp_thenStackRemovedAndInterruptRaised(self):
        # Given: an interrupt while the run records its secrets
        run, teardowns = cleanup_run(Path(self.directory.name))
        run.record_created_secrets = mock.Mock(side_effect=KeyboardInterrupt)

        # When / Then
        with self.assertRaises(KeyboardInterrupt):
            run.cleanup(False, self.REPORT)
        self.assertEqual(len(teardowns), 1)

    def test_givenCleanup_whenItRuns_thenFurtherSignalsAreIgnored(self):
        # Given
        run, teardowns = cleanup_run(Path(self.directory.name))

        # When
        failed = run.cleanup(False, self.REPORT)

        # Then: a second signal cannot interrupt the redaction or the teardown
        self.assertFalse(failed)
        self.assertEqual(teardowns, [(signal.SIG_IGN, signal.SIG_IGN)])


class RootTest(unittest.TestCase):

    def test_givenRoot_whenStarted_thenRefusedWithStatus2(self):
        # Given / When: the harness started as root (under sudo)
        output = StringIO()
        with mock.patch.object(harness.os, 'geteuid', return_value=0), redirect_stdout(output):
            status = harness.main([])

        # Then: before anything starts, with a message that says why
        self.assertEqual(status, 2)
        self.assertIn('as root', output.getvalue())


class PullImageTest(unittest.TestCase):

    def test_givenImagePresent_whenPulled_thenNoPull(self):
        # Given
        calls = []

        # When
        pulled = harness.pull_image('image', run=lambda arguments: calls.append(arguments) or 0, sleep=calls.append)

        # Then
        self.assertTrue(pulled)
        self.assertEqual(calls, [['docker', 'image', 'inspect', 'image']])

    def test_givenTwoTransientFailures_whenPulled_thenThirdAttemptSucceedsAfterBoundedDelays(self):
        # Given: the image is missing, and the registry fails twice
        results, sleeps = iter([1, 1, 1, 0]), []

        # When
        pulled = harness.pull_image('image', run=lambda arguments: next(results), sleep=sleeps.append)

        # Then
        self.assertTrue(pulled)
        self.assertEqual(sleeps, [10, 30])

    def test_givenRegistryDown_whenPulled_thenThreeAttemptsThenRefused(self):
        # Given
        pulls, sleeps = [], []

        def run(arguments):
            pulls.append(arguments)
            return 1

        # When
        pulled = harness.pull_image('image', run=run, sleep=sleeps.append)

        # Then
        self.assertFalse(pulled)
        self.assertEqual([arguments[:2] for arguments in pulls], [['docker', 'image']] + [['docker', 'pull']] * 3)
        self.assertEqual(sleeps, [10, 30])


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


def job(workflow, name):
    """The text of one job of a workflow file (from its key to the next job's)."""
    start = workflow.index(f'\n  {name}:\n')
    following = re.search(r'\n  [a-z0-9-]+:\n', workflow[start + 1:])
    return workflow[start:start + 1 + following.start()] if following else workflow[start:]


CREDENTIALS = re.compile(r'secrets\s*[.\[]|toJSON\(\s*secrets\s*\)|github\.token|GITHUB_TOKEN', re.IGNORECASE)
FOREIGN_ARTIFACT_INPUTS = re.compile(r'^\s+(?:run-id|repository|github-token):', re.MULTILINE)


def steps(text):
    """The steps of a job, each from its "- " line to the next."""
    return re.split(r'\n      - ', '\n' + text.split('\n    steps:\n', 1)[1])[1:] if '\n    steps:\n' in text else []


def isolation_problems(text):
    """What a job of the scripted quickstart lacks of its isolation: contents: read only, no secret,
    token or environment, every action pinned to a commit, every checkout without persisted
    credentials, the artifacts of this run only."""
    problems = []
    permissions = re.search(r'\n    permissions:\n((?:      .*\n)+)', text)
    if permissions is None or permissions.group(1).split() != ['contents:', 'read']:
        problems.append('permissions are not contents: read alone')
    if CREDENTIALS.search(text) or re.search(r'\n    environment:', text):
        problems.append('the job reads a secret or a token, or uses an environment')
    problems += [f'{action} is not pinned to a commit' for action in re.findall(r'uses: (\S+)', text)
                 if not re.search(r'@[0-9a-f]{40}$', action)]
    checkouts = [step for step in steps(text) if 'actions/checkout@' in step]
    if not checkouts or any('persist-credentials: false' not in step for step in checkouts):
        problems.append('a checkout persists its credentials')
    if any(FOREIGN_ARTIFACT_INPUTS.search(step) for step in steps(text) if 'actions/download-artifact@' in step):
        problems.append('an artifact download names another run, repository or token')
    return problems


def with_triggers(workflow, block):
    """The workflow with its on: key, in whatever form, replaced by `block`."""
    replaced = re.sub(r'^on:\n(?:(?:[ #].*)?\n)*?(?=^\S)', lambda _: block, workflow, count=1, flags=re.MULTILINE)
    assert replaced != workflow, 'the workflow has no block-form on: key'
    return replaced


def workflow_problems(workflow):
    """What a workflow holding a quickstart job lacks: read-only default permissions, and no trigger
    that runs it with a pull request's code and the base repository's privileges or on others' events
    (the triggers read by scripts/test_ci_cache_workflows.py's reader, in every form)."""
    problems = []
    if not re.search(r'^permissions:\n  contents: read\n(?!  )', workflow, re.MULTILINE):
        problems.append('the workflow permissions are not contents: read alone')
    triggers = WORKFLOWS.Workflow(REPOSITORY / '.github' / 'workflows' / 'x.yml', workflow).triggers
    problems += [f'the workflow runs on {trigger}' for trigger in ('pull_request_target', 'workflow_run', 'issue_comment')
                 if trigger in triggers]
    return problems


class WorkflowTest(unittest.TestCase):
    VERIFY = (REPOSITORY / '.github' / 'workflows' / 'verify.yml').read_text(encoding='utf-8')
    NIGHTLY = (REPOSITORY / '.github' / 'workflows' / 'nightly.yml').read_text(encoding='utf-8')

    def test_givenVerifyWorkflow_whenQuickstartJobRead_thenIsolatedAndOnTheImagesJobsImages(self):
        # When
        text = job(self.VERIFY, 'docs-site-quickstart')

        # Then: on the images job's images, only when the changes call for it, never under Release
        self.assertEqual(isolation_problems(text), [])
        self.assertIn('needs: [changes, images]', text)
        condition = re.search(r'\n    if: (.*)\n', text).group(1)
        for part in ("needs.changes.outputs.docs_quickstart == 'true'", "needs.images.result == 'success'",
                     "github.workflow != 'Release'"):
            self.assertIn(part, condition)
        self.assertIn('python3 scripts/verify-docs-quickstart.py --image hookrelay-review:local', text)
        self.assertIn('path: docs-site/build/quickstart/', text)

    def test_givenIsolationBroken_whenChecked_thenEachBreakReported(self):
        # Given
        text = job(self.VERIFY, 'docs-site-quickstart')
        broken = {
            'permissions': text.replace('      contents: read\n', '      contents: read\n      id-token: write\n', 1),
            'secret': text + '        env:\n          TOKEN: ${{ secrets.TOKEN }}\n',
            'environment': text.replace('\n    permissions:', '\n    environment: staging\n    permissions:', 1),
            'pin': text.replace(re.search(r'actions/checkout@[0-9a-f]{40}', text).group(0), 'actions/checkout@v7', 1),
            'credentials': text.replace('persist-credentials: false', 'persist-credentials: true'),
            'secret by index': text + "        env:\n          TOKEN: ${{ secrets['TOKEN'] }}\n",
            'every secret': text + '        env:\n          ALL: ${{ toJSON(secrets) }}\n',
            'job token': text + '        env:\n          TOKEN: ${{ github.token }}\n',
            'token variable': text + '        env:\n          GITHUB_TOKEN: x\n',
            'second checkout': text + '      - uses: actions/checkout@3d3c42e5aac5ba805825da76410c181273ba90b1 # v7.0.1\n        with:\n          path: other\n',
            'foreign artifact': text.replace('          name: e2e-images\n', '          name: e2e-images\n          run-id: 1\n          github-token: x\n', 1),
        }
        for name, variant in broken.items():
            with self.subTest(name):
                # When / Then
                self.assertNotEqual(isolation_problems(variant), [])

    def test_givenQuickstartWorkflows_whenRead_thenReadOnlyAndNoPrivilegedTrigger(self):
        for name, workflow in (('verify.yml', self.VERIFY), ('nightly.yml', self.NIGHTLY)):
            with self.subTest(name):
                # When / Then
                self.assertEqual(workflow_problems(workflow), [])
                broken = {'permissions': workflow.replace('\npermissions:\n  contents: read\n', '\npermissions: write-all\n', 1),
                          'mapping trigger': workflow.replace('\non:\n', '\non:\n  pull_request_target:\n', 1),
                          'flow trigger': with_triggers(workflow, 'on: [push, pull_request_target]\n'),
                          'flow mapping trigger': with_triggers(workflow, 'on: {push: {branches: [main]}, workflow_run: {}}\n'),
                          'scalar trigger': with_triggers(workflow, 'on: workflow_run\n'),
                          'list trigger': with_triggers(workflow, 'on:\n  - push\n  - issue_comment\n'),
                          'quoted key trigger': with_triggers(workflow, '"on":\n  pull_request_target:\n')}
                for form, variant in broken.items():
                    self.assertNotEqual(workflow_problems(variant), [], form)

    def test_givenQuickstartJobs_whenUploadRead_thenOnlyAfterTheReportsAreMarkedRedacted(self):
        for text in (job(self.VERIFY, 'docs-site-quickstart'), job(self.NIGHTLY, 'docs-quickstart')):
            # When
            uploads = [step for step in steps(text) if 'actions/upload-artifact@' in step]

            # Then: the marker that scripts/verify-docs-quickstart.py writes after its last redaction,
            # named without a leading dot, so hashFiles finds it whatever its dot-file handling
            self.assertEqual(harness.REDACTED_MARKER, 'REDACTED.txt')
            self.assertEqual(len(uploads), 1)
            self.assertIn("if: always() && hashFiles('docs-site/build/quickstart/REDACTED.txt') != ''", uploads[0])

    def test_givenQuickstartJobs_whenRunStepRead_thenPythonReplacesTheShell(self):
        for text in (job(self.VERIFY, 'docs-site-quickstart'), job(self.NIGHTLY, 'docs-quickstart')):
            # When
            runs = [step for step in steps(text) if 'scripts/verify-docs-quickstart.py --image' in step]

            # Then: a cancellation signals the step's process, which must be python3 for its SIGTERM
            # handler to redact the reports and remove the stack
            self.assertEqual(len(runs), 1)
            self.assertIn('run: exec python3 scripts/verify-docs-quickstart.py --image', runs[0])

    def test_givenVerifyQuickstartJob_whenImagesPulled_thenThePlaywrightImageWithBoundedRetries(self):
        # When
        load = next(step for step in steps(job(self.VERIFY, 'docs-site-quickstart')) if 'ci-images.py load' in step)

        # Then: through pull_image (three attempts, 10 s and 30 s apart), never a single docker pull
        self.assertIn('pull_image(sys.argv[1])', load)
        self.assertIn('pull_with_retries "$playwright"', load)
        self.assertNotIn('docker pull', load)

    def test_givenVerifyWorkflow_whenChangesAndImagesRead_thenTheQuickstartDecidesBoth(self):
        # When
        changes, images = job(self.VERIFY, 'changes'), job(self.VERIFY, 'images')

        # Then: the decision is an output; every event but a pull request (a push to main included)
        # runs every job, the scripted quickstart too, so no push depends on how far its diff reaches;
        # images also runs for a documentation-only change that needs the scripted quickstart
        self.assertIn('docs_quickstart: ${{ steps.classify.outputs.docs_quickstart }}', changes)
        self.assertNotIn('--push', changes)
        self.assertIn("printf 'docs_only=false\\ndocs_site=true\\ndocs_quickstart=true\\n'", changes)
        self.assertLess(changes.index('if [ "$EVENT_NAME" != pull_request ]; then\n            every_job "Event $EVENT_NAME"'),
                        changes.index('git diff --name-only'))
        self.assertEqual(changes.count('git diff --name-only'), 1)
        self.assertIn("needs.changes.outputs.docs_quickstart == 'true'", re.search(r'\n    if: (.*)\n', images).group(1))

    def test_givenBuildJob_whenRead_thenItRequiresTheQuickstartWheneverItIsExpected(self):
        # When
        text = job(self.VERIFY, 'build')

        # Then
        self.assertIn('docs-site-quickstart', re.search(r'needs: \[([^\]]*)\]', text).group(1))
        self.assertIn('DOCS_SITE_QUICKSTART: ${{ needs.docs-site-quickstart.result }}', text)
        self.assertIn('DOCS_QUICKSTART_NEEDED: ${{ needs.changes.outputs.docs_quickstart }}', text)
        self.assertIn('"docs-site-quickstart $DOCS_SITE_QUICKSTART $quickstart"', text)

    def test_givenNightlyWorkflow_whenQuickstartJobRead_thenIsolatedOnImagesItBuildsAndWithEverySample(self):
        # When
        text = job(self.NIGHTLY, 'docs-quickstart')

        # Then: the same run, every night against the default branch, on images built from source
        self.assertEqual(isolation_problems(text), [])
        for image in ('hookrelay-review:local backend', 'hookrelay-postgres:local deploy/postgres',
                      'hookrelay-keycloak:local deploy/keycloak', 'hookrelay-frontend:local frontend'):
            self.assertIn(f'docker build --progress=plain -t {image}', text)
        self.assertIn('python3 scripts/verify-docs-quickstart.py --image hookrelay-review:local', text)
        self.assertNotIn('--skip-samples', text)
        # and the tour's screenshots into the runner's temporary directory (nothing is committed)
        self.assertIn('--screenshots --screenshot-dir "$RUNNER_TEMP/tour"', text)


if __name__ == '__main__':
    unittest.main()
