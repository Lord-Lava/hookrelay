"""Unit tests for scripts/verify-dashboard-e2e.py (step F.3 of docs/FRONTEND_PLAN.md).

The pure helpers: the Playwright image and package versions, the browser-project selection (and its
agreement with frontend/playwright.config.ts and the browser matrix of the Verify workflow), the
docker run command of each phase, the backend override of the backend-401 phase, the JUnit totals
and each phase's verdict for every selection, the expected test counts read from the spec files, the log capture before the backend is recreated,
the log scan and the log mirror (with a fake docker first on PATH), the removal of the Playwright
container and of the stack, and the report directory's bounds. The stack itself is exercised by
running the script.
"""
import ast
import contextlib
import importlib.util
import io
import json
import os
import re
import subprocess
import tempfile
import unittest
from pathlib import Path
from unittest import mock

SCRIPT = Path(__file__).with_name('verify-dashboard-e2e.py')
_spec = importlib.util.spec_from_file_location('verify_dashboard_e2e', SCRIPT)
e2e = importlib.util.module_from_spec(_spec)
_spec.loader.exec_module(e2e)

REPOSITORY = Path(__file__).resolve().parent.parent
JUNIT = '''<?xml version="1.0" encoding="UTF-8"?>
<testsuites tests="4" failures="1" skipped="0" errors="0">
<testsuite name="auth.spec.ts" hostname="chromium" tests="2" failures="1" skipped="0" errors="0">
<testcase name="givenA_whenB_thenC" classname="auth.spec.ts"></testcase>
<testcase name="givenD_whenE_thenF" classname="auth.spec.ts"><failure message="expected">x</failure></testcase>
</testsuite>
<testsuite name="auth.spec.ts" hostname="firefox" tests="2" failures="0" skipped="1" errors="0">
<testcase name="givenA_whenB_thenC" classname="auth.spec.ts"></testcase>
<testcase name="givenD_whenE_thenF" classname="auth.spec.ts"><skipped/></testcase>
</testsuite>
</testsuites>
'''


class FakePlaywrightProcess:
    """A subprocess.Popen stand-in of a Playwright run: its output lines, then an exit or a timeout."""

    def __init__(self, lines, returncode=0, timeout=False):
        self.stdout = iter(lines)
        self.returncode, self.timeout, self.killed = returncode, timeout, False

    def wait(self, timeout=None):
        if self.timeout and not self.killed:
            raise subprocess.TimeoutExpired('docker run', timeout)
        return self.returncode

    def kill(self):
        self.killed = True


class VerifyDashboardE2eTest(unittest.TestCase):

    # ==================== VERSIONS ====================

    def test_givenComposeUpFailedBeforeAnyContainer_whenChecked_thenComposeErrorReportedAndRunStops(self):
        # Given: `up` failed and `ps -aq` lists nothing
        started = subprocess.CompletedProcess([], 1, '', 'Error: Pool overlaps with other one on this address space')
        live = mock.Mock()
        live.compose.return_value = subprocess.CompletedProcess([], 0, '', '')
        report = mock.Mock()

        # When / Then
        with self.assertRaises(RuntimeError):
            e2e.require_containers(started, live, report)
        report.check.assert_called_once()
        name, passed, detail = report.check.call_args.args
        self.assertEqual(('e2e-stack-healthy', False), (name, passed))
        self.assertIn('Pool overlaps', detail)
        live.inspect.assert_not_called()

    def test_givenComposeUpFailedWithContainers_whenChecked_thenStatesAreInspectedAsBefore(self):
        # Given: `up` failed but containers exist (an unhealthy service), so their states explain it
        started = subprocess.CompletedProcess([], 1, '', 'dependency failed to start')
        live = mock.Mock()
        live.compose.return_value = subprocess.CompletedProcess([], 0, 'abc123\n', '')
        report = mock.Mock()

        # When
        e2e.require_containers(started, live, report)

        # Then
        report.check.assert_not_called()

    def test_givenPinnedPlaywrightReference_whenVersionRead_thenItsVersion(self):
        # When / Then
        self.assertEqual('1.65.2', e2e.image_version(e2e.PLAYWRIGHT_IMAGE))
        self.assertIsNone(e2e.image_version('mcr.microsoft.com/playwright:v1.65.2-noble'))
        self.assertIsNone(e2e.image_version('mcr.microsoft.com/playwright:latest@sha256:' + 'a' * 64))

    def test_givenRepositoryPins_whenCompared_thenImageVersionEqualsTheLockedPlaywrightPackage(self):
        # Given
        package = json.loads((REPOSITORY / 'frontend' / 'package.json').read_text(encoding='utf-8'))
        lock = json.loads((REPOSITORY / 'frontend' / 'package-lock.json').read_text(encoding='utf-8'))

        # When
        image = e2e.image_version(e2e.PLAYWRIGHT_IMAGE)

        # Then: the browsers of the image are the ones this Playwright release drives
        self.assertEqual(package['devDependencies']['@playwright/test'], image)
        self.assertEqual(lock['packages']['node_modules/@playwright/test']['version'], image)
        self.assertEqual(lock['packages']['node_modules/playwright-core']['version'], image)

    def test_givenFrontendDirectory_whenInstalledPlaywrightRead_thenVersionOrNone(self):
        with tempfile.TemporaryDirectory() as directory:
            # Given
            manifest = Path(directory) / 'node_modules' / '@playwright' / 'test' / 'package.json'

            # When / Then
            self.assertIsNone(e2e.installed_playwright(directory))
            manifest.parent.mkdir(parents=True)
            manifest.write_text('{"name": "@playwright/test", "version": "1.65.2"}')
            self.assertEqual('1.65.2', e2e.installed_playwright(directory))

    # ==================== COMMANDS ====================

    def test_givenEachPhase_whenCommandBuilt_thenPinnedImageInCaddysNamespaceWithoutSecretArguments(self):
        for phase, selection in (('main', ['--grep-invert', '@backend-401']), ('backend-401', ['--grep', '@backend-401'])):
            with self.subTest(phase=phase):
                # When
                command = e2e.playwright_command('caddy0123', '501:20', Path('/repo/frontend'), Path('/s'), Path('/l'),
                                                 Path('/o'), phase, name=f'run0123-playwright-{phase}',
                                                 mailbox=Path('/m'))

                # Then
                self.assertEqual(['docker', 'run', '--rm', '--network', 'container:caddy0123', '--user', '501:20'],
                                 command[:7])
                self.assertIn(e2e.PLAYWRIGHT_IMAGE, command)
                self.assertEqual(selection, command[-2:])
                self.assertIn('/repo/frontend:/work:ro', command)
                self.assertIn('/l:/e2e-logs:ro', command)
                self.assertIn(f'HOOKRELAY_E2E_OUTPUT_DIR=/e2e-output/{phase}', command)
                self.assertIn('HOOKRELAY_E2E_ADMIN_PASSWORD_FILE=/e2e-state/admin-password', command)
                self.assertIn('HOOKRELAY_E2E_PAGING_FILE=/e2e-state/paging.json', command)
                self.assertIn('HOOKRELAY_E2E_SECRETS_FILE=/e2e-state/created-secrets.txt', command)
                self.assertIn('/s/hosts:/etc/hosts:ro', command)
                self.assertIn('ALL', command[command.index('--cap-drop') + 1])
                self.assertEqual(f'run0123-playwright-{phase}', command[command.index('--name') + 1])
                self.assertEqual(['--project', 'chromium', '--project', 'firefox'], command[-6:-2])
                self.assertFalse([argument for argument in command if 'PASSWORD=' in argument])
                self.assertIn('HOOKRELAY_E2E_RECEIVER_URL=https://receiver.smoke.test', command)
                # The fake email provider's mailbox, read-only (docs/EMAIL_PLAN.md E3)
                self.assertIn('/m:/e2e-mailbox:ro', command)
                self.assertIn('HOOKRELAY_E2E_MAILBOX_DIR=/e2e-mailbox', command)

    def test_givenDeliveredInvitationEmails_whenTokensCollected_thenEachTokenOnceForTheLeakCheck(self):
        # Given: the same link in the text and the HTML part, and a second email
        first = 'hri_' + 'A' * 43
        second = 'hri_' + 'B' * 43
        messages = [{'text': f'https://dash/invitations/accept#token={first}', 'html': f'href="#token={first}"'},
                    {'text': f'link {second}', 'html': None}, {'text': 'no link'}]

        # When
        tokens = e2e.mailbox_tokens(messages)

        # Then
        self.assertEqual({first, second}, set(tokens.values()))
        self.assertEqual(2, len(tokens))

    # ==================== WEBHOOK RECEIVER (F.6) ====================

    def _helpers(self):
        """scripts/verify-compose.py, whose R7.3 receiver, subnet and TLS helpers the override reuses."""
        location = Path(__file__).with_name('verify-compose.py')
        module_spec = importlib.util.spec_from_file_location('verify_compose_for_test', location)
        module = importlib.util.module_from_spec(module_spec)
        module_spec.loader.exec_module(module)
        return module

    def test_givenReceiverMaterial_whenOverrideRendered_thenHardenedReceiverOnItsOwnRoutableNetwork(self):
        # Given
        helpers = self._helpers()
        subnet = helpers.smoke_network('11.111.42.0/24')
        material = {'cert': Path('/t/tls/receiver.crt'), 'key': Path('/t/tls/receiver.key'), 'truststore': Path('/t/tls/truststore.p12')}

        # When
        override = json.loads(e2e.receiver_override(helpers, subnet, material, Path('/t/receiver-log'), '501:20'))

        # Then: the receiver is the R7.3 script over HTTPS on 443, non-root, read-only, without
        # capabilities, never published, reachable as receiver.smoke.test on an internal network
        receiver = override['services']['receiver']
        self.assertEqual(helpers.RECEIVER_IMAGE, receiver['image'])
        self.assertEqual('501:20', receiver['user'])
        self.assertTrue(receiver['read_only'])
        self.assertEqual(['ALL'], receiver['cap_drop'])
        self.assertEqual(['no-new-privileges:true'], receiver['security_opt'])
        self.assertNotIn('ports', receiver)
        self.assertEqual(['python3', '/opt/receiver/smoke-receiver.py', '--cert', '/run/e2e-receiver/receiver.crt',
                          '--key', '/run/e2e-receiver/receiver.key', '--log-dir', '/var/log/receiver'], receiver['command'])
        self.assertIn(f'{helpers.RECEIVER_SCRIPT}:/opt/receiver/smoke-receiver.py:ro', receiver['volumes'])
        self.assertEqual({'ipv4_address': '11.111.42.10', 'aliases': ['receiver.smoke.test']}, receiver['networks']['webhooks'])
        network = override['networks']['webhooks']
        self.assertTrue(network['internal'])
        self.assertFalse(network['enable_ipv6'])
        self.assertEqual([{'subnet': '11.111.42.0/24', 'ip_range': '11.111.42.128/25'}], network['ipam']['config'])

    def test_givenReceiverOverride_whenRendered_thenBackendTrustsTheRunsCaAndRunsTheDispatcherOnly(self):
        # Given
        helpers = self._helpers()
        material = {'cert': Path('/t/c.crt'), 'key': Path('/t/c.key'), 'truststore': Path('/t/truststore.p12')}

        # When
        backend = json.loads(e2e.receiver_override(helpers, helpers.smoke_network('11.111.7.0/24'), material, Path('/t/l'), '1:1'))['services']['backend']

        # Then: only the JVM's standard trust-store properties (the store holds the CA certificate and has
        # no password) and the dispatcher switch; no application property is set or relaxed
        self.assertEqual({'DELIVERY_DISPATCHER_ENABLED': 'true',
                          'JAVA_TOOL_OPTIONS': '-Djavax.net.ssl.trustStore=/run/e2e-receiver/truststore.p12 -Djavax.net.ssl.trustStoreType=PKCS12'},
                         backend['environment'])
        self.assertNotIn('assword', backend['environment']['JAVA_TOOL_OPTIONS'])
        self.assertEqual(['/t/truststore.p12:/run/e2e-receiver/truststore.p12:ro'], backend['volumes'])
        self.assertEqual({'webhooks': {}}, backend['networks'])
        self.assertEqual({'receiver': {'condition': 'service_healthy'}}, backend['depends_on'])

    # ==================== KEYCLOAK ADMIN FAULT (F.7) ====================

    def test_givenFaultOverride_whenRendered_thenHardenedProxyOnEdgeInFrontOfKeycloak(self):
        # Given
        helpers = self._helpers()

        # When
        override = json.loads(e2e.keycloak_admin_fault_override(helpers, '501:20'))

        # Then: the proxy script, non-root, read-only, without capabilities, never published, on edge
        proxy = override['services']['keycloak-admin-fault']
        self.assertEqual(helpers.RECEIVER_IMAGE, proxy['image'])
        self.assertEqual('501:20', proxy['user'])
        self.assertTrue(proxy['read_only'])
        self.assertEqual(['ALL'], proxy['cap_drop'])
        self.assertEqual(['no-new-privileges:true'], proxy['security_opt'])
        self.assertNotIn('ports', proxy)
        self.assertEqual({'edge': {'ipv4_address': '172.30.0.250'}}, proxy['networks'])
        self.assertEqual([f'{e2e.FAULT_SCRIPT}:/opt/fault/keycloak-admin-fault-proxy.py:ro'], proxy['volumes'])
        self.assertEqual(['python3', '/opt/fault/keycloak-admin-fault-proxy.py', '--upstream', 'keycloak-edge:8080', '--port', '8080',
                          '--fail-once-email', '^e2e-[a-z]+-deletionpending-[0-9a-f]{12}@example\\.test$$',
                          '--delay-lookup-fail-delete-email', '^e2e-[a-z]+-deletiondelayed-[0-9a-f]{12}@example\\.test$$',
                          '--fault-delay-seconds', '2.8'], proxy['command'])
        self.assertTrue(e2e.FAULT_SCRIPT.is_file())

    def test_givenFaultAddress_whenComparedWithTheStack_thenOnEdgeAndNoServicesAddress(self):
        # Given: the fixed addresses of compose.prod.yml (verify-compose-prod.py's ADDRESSES)
        import ipaddress
        vcp = e2e.load_verify_compose_prod()
        taken = {address for networks in vcp.ADDRESSES.values() for address in networks.values()}

        # Then: PR #95's CI failure ("Address already in use"): the fault proxy held Prometheus's edge address
        self.assertNotIn(e2e.FAULT_ADDRESS, taken)
        self.assertIn(ipaddress.ip_address(e2e.FAULT_ADDRESS), ipaddress.ip_network(vcp.NETWORKS['edge']['subnet']))

    def test_givenSmokeEnvironmentFile_whenPrivateAlertsUsed_thenPrivateReceiversOnAStagingNameOnly(self):
        with tempfile.TemporaryDirectory() as scratch:
            # Given
            env_file = Path(scratch) / 'env'
            env_file.write_text('# HOOKRELAY_ALERT_RECEIVER=email (a comment)\nHOOKRELAY_ALERT_RECEIVER=email\n'
                                'HOOKRELAY_ENVIRONMENT=smoke\nHOOKRELAY_ALERT_SMTP_HOST=smtp.example.invalid\n')

            # When
            e2e.use_private_alerts(env_file)

            # Then: what the renderer and compose.alert-private.yml need, nothing else changed
            self.assertEqual(['# HOOKRELAY_ALERT_RECEIVER=email (a comment)', 'HOOKRELAY_ALERT_RECEIVER=private',
                              'HOOKRELAY_ENVIRONMENT=staging', 'HOOKRELAY_ALERT_SMTP_HOST=smtp.example.invalid'],
                             env_file.read_text().splitlines())

    def test_givenHarness_whenRead_thenTheStackGetsTheMonitoringInputsOfComposeProd(self):
        # Given
        text = SCRIPT.read_text(encoding='utf-8')
        main = text.split('\ndef run(args):', 1)[1].split('\ndef ', 1)[0]

        # Then: Alertmanager's configuration rendered before `up`, private receivers with their overlay
        self.assertLess(main.index('vcp.smoke_env_file('), main.index('use_private_alerts(env_file)'))
        self.assertIn('vcp.ALERT_PRIVATE_FILE', main)
        self.assertLess(main.index('vcp.render_alertmanager(env_file)'), main.index("live.compose('up'"))

    def test_givenFaultOverride_whenRendered_thenBackendAdminClientThroughProxyAndJobAfterAnHour(self):
        # When
        backend = json.loads(e2e.keycloak_admin_fault_override(self._helpers(), '1:1'))['services']['backend']

        # Then: only the admin client's base URL (a dotless internal host, as CFG-16 requires) and the
        # job's interval change; no secret, no other property
        self.assertEqual({'HOOKRELAY_KEYCLOAK_ADMIN_BASE_URL': 'http://keycloak-admin-fault:8080',
                          'HOOKRELAY_CONSOLE_OFFBOARDING_RETRYINTERVAL': '1h'}, backend['environment'])
        self.assertEqual({'keycloak-admin-fault': {'condition': 'service_healthy'}}, backend['depends_on'])

    def test_givenGlobalSetupAddresses_whenMatched_thenOnlyTheDeletionPendingUsersFailOnce(self):
        # Given: frontend/e2e/global-setup.ts writes e2e-<project>-<label in lower case>-<12 hex>@example.test
        import re
        setup = (REPOSITORY / 'frontend' / 'e2e' / 'global-setup.ts').read_text(encoding='utf-8')
        support = (REPOSITORY / 'frontend' / 'e2e' / 'support.ts').read_text(encoding='utf-8')

        # When / Then
        self.assertIn("`e2e-${project}-${label.toLowerCase()}-${randomBytes(6).toString('hex')}@example.test`", setup)
        self.assertIn("'deletionPending',", support)
        self.assertIn("'deletionDelayed',", support)
        self.assertRegex('e2e-firefox-deletionpending-0a1b2c3d4e5f@example.test', e2e.FAULT_EMAILS)
        self.assertIsNone(re.fullmatch(e2e.FAULT_EMAILS, 'e2e-firefox-deleter-0a1b2c3d4e5f@example.test'))
        self.assertIsNone(re.fullmatch(e2e.FAULT_EMAILS, 'e2e-firefox-deletionpendingx-0a1b2c3d4e5f@example.test'))
        self.assertRegex('e2e-chromium-deletiondelayed-0a1b2c3d4e5f@example.test', e2e.DELAY_DELETE_EMAILS)
        self.assertIsNone(re.fullmatch(e2e.DELAY_DELETE_EMAILS, 'e2e-chromium-deletionpending-0a1b2c3d4e5f@example.test'))

    def test_givenReceiverHost_whenCompared_thenTheHostOfVerifyComposeAndItsCertificate(self):
        # Given / When / Then: the tests' endpoint URLs use the name the leaf certificate is issued for
        self.assertEqual(self._helpers().RECEIVER_HOST, e2e.RECEIVER_HOST)

    def test_givenE2eHosts_whenHostsFileWritten_thenEveryHostOnTheLoopback(self):
        # When
        hosts = e2e.hosts_file()

        # Then: the test runner's own HTTP client resolves the stack's names to Caddy's listener
        self.assertEqual('127.0.0.1\tlocalhost app.localhost auth.localhost api.localhost evil.localhost\n::1\tlocalhost\n', hosts)

    def test_givenProject_whenAuditSeeded_thenSixtyEventsTheOtherActorsTheWidestRowAndAnAdminInvitation(self):
        # Given
        seed = e2e.audit_seed('firefox')

        # When
        sql = e2e.audit_seed_sql(seed)

        # Then: 55 events of the filtered project and 5 others, one of each other actor, the widest
        # row of the contract within the database's 2,048 bytes of details; the token only as its hash
        values = sql.split('target_id, details, request_id, created_at) VALUES\n', 1)[1].split(';\n', 1)[0].split(',\n')
        self.assertEqual(60, len(values))
        self.assertEqual(55, sum(f"'{seed['projectId']}', 'USER'" in row for row in values))
        self.assertEqual(1, sum("'SYSTEM', NULL" in row for row in values))
        self.assertEqual(1, sum("'OPERATOR', NULL" in row for row in values))
        self.assertEqual(320, len(seed['wideActorEmail']))
        wide = next(row for row in values if seed['wideActorId'] in row)
        details = wide[wide.index("'{\"") + 1:wide.index("}'") + 1]
        self.assertLessEqual(len(e2e.json.dumps(e2e.json.loads(details))), 2048)
        self.assertEqual(7, len(e2e.json.loads(details)))
        self.assertTrue(all(len(key) == 48 and len(value) == 200 for key, value in e2e.json.loads(details).items()))
        self.assertIn(f"'{'Z' * 48}', '{'T' * 24}'", wide)
        self.assertIn(f"'{'r' * 64}'", wide)
        self.assertRegex(seed['email'], r'^e2e-audit-paging-firefox-[0-9a-f]{8}@example\.test$')
        self.assertIn(f"'{seed['email']}', 'admin'", sql)
        self.assertNotIn(seed['token'], sql)
        self.assertIn(e2e.hashlib.sha256(seed['token'].encode()).hexdigest(), sql)
        self.assertTrue(sql.startswith('BEGIN;\n') and sql.endswith('COMMIT;\n'))

    def test_givenProject_whenPagingSeeded_thenFiftyNineMembersAndAViewerInvitationForTheProjectsAddress(self):
        # Given
        seed = e2e.paging_seed('chromium')

        # When
        sql = e2e.paging_seed_sql(seed)

        # Then: one transaction, the owner first, the members in join order, the token only as its hash
        self.assertEqual(59, len(seed['members']))
        self.assertEqual(59, len({member['email'] for member in seed['members']}))
        self.assertEqual('Paging member 01', seed['members'][0]['name'])
        self.assertRegex(seed['token'], r'^hri_[A-Za-z0-9_-]{43}$')
        self.assertRegex(seed['email'], r'^e2e-paging-chromium-[0-9a-f]{8}@example\.test$')
        self.assertTrue(sql.startswith('BEGIN;\n') and sql.endswith('COMMIT;\n'))
        self.assertNotIn(seed['token'], sql)
        self.assertIn(e2e.hashlib.sha256(seed['token'].encode()).hexdigest(), sql)
        self.assertIn(f"'{seed['organizationId']}', '{seed['members'][0]['id']}', 'owner'", sql)
        self.assertEqual(58, sql.count("'viewer', now() - interval '1 day'"))
        self.assertIn("interval '1 second' * 58", sql)
        literals = e2e.re.findall(r"'([^']*)'", sql)
        self.assertEqual([], [literal for literal in literals if not e2e.re.fullmatch(r'[A-Za-z0-9 @._:-]*', literal)])

    def test_givenUsersFile_whenPasswordsCollected_thenEveryUserOfEveryProject(self):
        # Given
        users = {'chromium': {'primary': {'email': 'a@x', 'password': 'p1'}, 'invitee': {'email': 'b@x', 'password': 'p2'}},
                 'firefox': {'primary': {'email': 'c@x', 'password': 'p3'}, 'broken': 'x'}}

        # When / Then
        self.assertEqual({'test user chromium primary password': 'p1', 'test user chromium invitee password': 'p2',
                          'test user firefox primary password': 'p3'}, e2e.user_passwords(users))
        self.assertEqual({}, e2e.user_passwords({}))

    def test_givenCreatedSecretsFile_whenCollected_thenEverySecretLineForTheLogScan(self):
        # Given: the lines the tests appended, with a blank line and surrounding white space
        text = 'hr_live_AAAAAAAAAAAA_one\n\n  hr_live_BBBBBBBBBBBB_two  \n'

        # When / Then
        self.assertEqual({'secret 1 created by a test (an API key or a signing secret)': 'hr_live_AAAAAAAAAAAA_one',
                          'secret 3 created by a test (an API key or a signing secret)': 'hr_live_BBBBBBBBBBBB_two'},
                         e2e.created_secrets(text))
        self.assertEqual({}, e2e.created_secrets(''))

    def test_givenSelectedProjects_whenCommandBuilt_thenPlaywrightRunsExactlyThoseProjects(self):
        cases = {('chromium',): ['--project', 'chromium'], ('firefox',): ['--project', 'firefox'],
                 ('chromium', 'firefox'): ['--project', 'chromium', '--project', 'firefox']}
        for projects, expected in cases.items():
            with self.subTest(projects=projects):
                # When
                command = e2e.playwright_command('caddy0123', '501:20', Path('/repo/frontend'), Path('/s'), Path('/l'),
                                                 Path('/o'), 'main', name='run0123-playwright-main', mailbox=Path('/m'),
                                                 projects=projects)

                # Then: the project flags come right before the phase's grep selection
                tail = command[command.index('playwright.config.ts') + 1:]
                self.assertEqual(expected + ['--grep-invert', '@backend-401'], tail)

    def test_givenSelectedSpecs_whenCommandBuilt_thenAnchoredFileFiltersFollowSelection(self):
        # When
        command = e2e.playwright_command('caddy0123', '501:20', Path('/repo/frontend'), Path('/s'), Path('/l'),
                                         Path('/o'), 'main', name='run0123-playwright-main', mailbox=Path('/m'),
                                         projects=('firefox',),
                                         specs=('auth.spec.ts', 'organizations.spec.ts'))

        # Then
        tail = command[command.index('playwright.config.ts') + 1:]
        self.assertEqual(['--project', 'firefox', '--grep-invert', '@backend-401',
                          r'e2e/auth\.spec\.ts$', r'e2e/organizations\.spec\.ts$'], tail)

    # ==================== BROWSER PROJECTS ====================

    def test_givenRequestedProjects_whenSelected_thenConfigOrderWithoutDuplicatesAndEveryProjectByDefault(self):
        cases = ((None, ('chromium', 'firefox')), ([], ('chromium', 'firefox')), (['firefox'], ('firefox',)),
                 (['chromium'], ('chromium',)), (['firefox', 'chromium', 'firefox'], ('chromium', 'firefox')))
        for requested, expected in cases:
            with self.subTest(requested=requested):
                # When / Then
                self.assertEqual(expected, e2e.selected_projects(requested))

    def test_givenUnknownProject_whenArgumentsParsed_thenUsageErrorBeforeAnythingRuns(self):
        # Given: a project that frontend/playwright.config.ts does not define
        with mock.patch.object(e2e, 'run') as run, contextlib.redirect_stderr(io.StringIO()) as err:
            # When / Then
            with self.assertRaises(SystemExit) as raised:
                e2e.main(['--project', 'webkit'])
        self.assertEqual(2, raised.exception.code)
        self.assertIn('webkit', err.getvalue())
        run.assert_not_called()

    def test_givenProjectArguments_whenArgumentsParsed_thenTheSelectionReachesTheRun(self):
        for argv, expected in ((['--project', 'firefox'], ['firefox']), ([], None),
                               (['--project', 'chromium', '--project', 'firefox'], ['chromium', 'firefox'])):
            with self.subTest(argv=argv):
                # Given
                with mock.patch.object(e2e, 'run', return_value=0) as run, \
                        mock.patch.object(e2e.shutil, 'which', return_value='/usr/bin/docker'):
                    # When
                    status = e2e.main(argv)

                # Then
                self.assertEqual(0, status)
                self.assertEqual(expected, run.call_args.args[0].projects)

    def test_givenPlaywrightConfig_whenProjectsRead_thenTheyAreExactlyTheHarnessProjects(self):
        # Given
        config = (REPOSITORY / 'frontend' / 'playwright.config.ts').read_text(encoding='utf-8')

        # When
        projects = re.findall(r"^\s+name:\s*'([^']+)'", config, re.MULTILINE)

        # Then: a project added to the config must be added to the harness (and to CI's matrix)
        self.assertEqual(list(e2e.PROJECTS), projects)

    def test_givenVerifyWorkflow_whenBrowserMatrixRead_thenOneJobPerProjectAndShard(self):
        # Given
        workflow = (REPOSITORY / '.github' / 'workflows' / 'verify.yml').read_text(encoding='utf-8')
        checks = workflow[workflow.index('\n  checks:\n'):workflow.index('\n  test-shard-1:\n')]
        job = workflow[workflow.index('\n  frontend-e2e:\n'):workflow.index('\n  static-analysis-typescript:\n')]
        problems, shard_count, _ = e2e.check_shard_plan(REPOSITORY / 'frontend')
        self.assertEqual([], problems)

        # When
        browsers = re.findall(r'^\s+browser:\s*\[([^\]]*)\]\s*$', job, re.MULTILINE)
        shards = re.findall(r'^\s+shard:\s*\[([^\]]*)\]\s*$', job, re.MULTILINE)

        # Then: every (browser, shard) runs in a job of its own, checks validates the shard plan,
        # the job passes its browser and shard to the script, and report artifacts do not collide
        self.assertIn('verify-dashboard-e2e.py --check-shards', checks)
        self.assertEqual([', '.join(e2e.PROJECTS)], browsers)
        self.assertEqual([', '.join(str(s) for s in range(1, shard_count + 1))], shards)
        self.assertIn('fail-fast: false', job)
        self.assertRegex(job, r'verify-dashboard-e2e\.py [^\n]*--project "\$BROWSER" [^\n]*--shard "\$SHARD"')
        self.assertIn('BROWSER: ${{ matrix.browser }}', job)
        self.assertIn('SHARD: ${{ matrix.shard }}', job)
        self.assertIn('name: frontend-e2e-reports-${{ matrix.browser }}-shard-${{ matrix.shard }}', job)

    def test_givenTimedOutPlaywrightRun_whenRun_thenNamedContainerRemovedAndTimeoutRaised(self):
        # Given: the docker CLI times out; killing it would leave the container running
        calls = []
        process = FakePlaywrightProcess([], timeout=True)

        def fake_run(command, **_):
            calls.append(command)
            return subprocess.CompletedProcess(command, 0, '', '')

        # When / Then
        with mock.patch.object(e2e.subprocess, 'Popen', return_value=process), \
                mock.patch.object(e2e.subprocess, 'run', side_effect=fake_run), contextlib.redirect_stdout(io.StringIO()):
            with self.assertRaises(subprocess.TimeoutExpired):
                e2e.run_playwright(['docker', 'run', '--name', 'run0123-playwright-main'], 'run0123-playwright-main')
        self.assertTrue(process.killed)
        self.assertEqual(['docker', 'rm', '-f', 'run0123-playwright-main'], calls[-1][:4])

    def test_givenFinishedPlaywrightRun_whenRun_thenExitStatusReturnedAndContainerRemovalAttempted(self):
        # Given
        calls = []

        def fake_run(command, **_):
            calls.append(command)
            return subprocess.CompletedProcess(command, 0, '', '')

        # When
        with mock.patch.object(e2e.subprocess, 'Popen', return_value=FakePlaywrightProcess(['  ok 1 test\n'], returncode=1)), \
                mock.patch.object(e2e.subprocess, 'run', side_effect=fake_run), contextlib.redirect_stdout(io.StringIO()):
            status = e2e.run_playwright(['docker', 'run'], 'run0123-playwright-main')

        # Then
        self.assertEqual(1, status)
        self.assertEqual(['docker', 'rm', '-f', 'run0123-playwright-main'], calls[-1][:4])

    def test_givenFailureMessageQuotingSecrets_whenPlaywrightOutputCopied_thenEachRedacted(self):
        # Given: a failure message that quotes a log line with an ID token, a known generated secret,
        # an API key, a signing secret (percent-encoded too) and an invitation token
        token = 'eyJhbGciOiJSUzI1NiJ9.eyJzdWIiOiJ1c2VyLTEifQ.c2lnbmF0dXJl'
        api_key = 'hr_live_' + 'A' * 12 + '_' + 'b' * 43
        signing = 'whsec_' + 'C' * 43 + '='
        invitation = 'hri_' + 'd' * 43
        lines = [f'Received string: "x-action-redirect: /logout?id_token_hint={token}"\n',
                 f'generated-admin-secret {api_key} {signing} whsec_{"E" * 43}%3D {invitation}\n']
        out = io.StringIO()

        # When
        e2e.copy_redacted(lines, ('generated-admin-secret',), out)

        # Then
        printed = out.getvalue()
        for secret in (token, 'generated-admin-secret', api_key, signing, 'E' * 43, invitation):
            self.assertNotIn(secret, printed)
        self.assertEqual(6, printed.count('[redacted]'))

    def test_givenJunitReportWithAToken_whenRedacted_thenStillXmlWithoutTheToken(self):
        # Given
        token = 'eyJhbGciOiJSUzI1NiJ9.eyJzdWIiOiJ1c2VyLTEifQ.c2lnbmF0dXJl'
        with tempfile.TemporaryDirectory() as directory:
            report = Path(directory) / 'junit.xml'
            report.write_text(f'<testsuites><testsuite name="x" tests="1"><testcase name="t"><failure message="{token}"/></testcase></testsuite></testsuites>')

            # When
            e2e.redact_report(report, ())

            # Then
            text = report.read_text()
            self.assertNotIn(token, text)
            self.assertEqual('[redacted]', e2e.ElementTree.parse(report).find('.//failure').get('message'))

    # ==================== TEARDOWN AND REPORT DIRECTORY ====================

    def test_givenRunSource_whenBindingsOfProjectListed_thenOnlyTheRunsComposeProject(self):
        # Given: run()'s own bindings of `project`, nested comprehensions and functions aside (their
        # names are their own scope); a loop over the browser projects once rebound it to "firefox",
        # which the Playwright containers' names and teardown() then used (CodeRabbit on #71)
        tree = ast.parse(SCRIPT.read_text(encoding='utf-8'))
        run = next(node for node in tree.body if isinstance(node, ast.FunctionDef) and node.name == 'run')
        own_scope = (ast.ListComp, ast.SetComp, ast.DictComp, ast.GeneratorExp, ast.Lambda,
                     ast.FunctionDef, ast.AsyncFunctionDef, ast.ClassDef)

        def stores(node):
            for child in ast.iter_child_nodes(node):
                if isinstance(child, own_scope):
                    continue
                if isinstance(child, ast.Name) and isinstance(child.ctx, ast.Store) and child.id == 'project':
                    yield child.lineno
                yield from stores(child)

        # When
        bindings = list(stores(run))

        # Then: the one assignment of the run's identifier
        self.assertEqual(1, len(bindings), bindings)

    def test_givenRunIdentifier_whenPlaywrightContainerNamed_thenNamedAfterTheRun(self):
        # When / Then
        self.assertEqual('hookrelay-dashboard-e2e-0123abcd-playwright-main', e2e.playwright_container_name('hookrelay-dashboard-e2e-0123abcd', 'main'))
        self.assertEqual('hookrelay-dashboard-e2e-0123abcd-playwright-backend-401',
                         e2e.playwright_container_name('hookrelay-dashboard-e2e-0123abcd', 'backend-401'))

    def test_givenTeardownOutcome_whenStackRemoved_thenFailureReportedWithTheProject(self):
        for code, volume_code, expected in ((0, 0, True), (1, 0, False), (0, 1, False)):
            with self.subTest(code=code, volume_code=volume_code):
                # Given
                live = mock.Mock()
                live.compose.return_value = subprocess.CompletedProcess([], code, '', 'network is in use')
                out = io.StringIO()

                # When
                with contextlib.redirect_stdout(out), mock.patch.object(
                        e2e.subprocess, 'run', return_value=subprocess.CompletedProcess([], volume_code, '', '')) as run:
                    removed = e2e.teardown(live, 'hookrelay-dashboard-e2e-0123abcd')

                # Then the project and its external PostgreSQL volume are removed
                self.assertIs(expected, removed)
                self.assertEqual(('down', '--volumes', '--remove-orphans', '--timeout', '30'), live.compose.call_args.args)
                self.assertEqual(['docker', 'volume', 'rm', '-f', 'hookrelay-dashboard-e2e-0123abcd_postgres_data'],
                                 run.call_args.args[0])
                if expected:
                    self.assertEqual('', out.getvalue())
                else:
                    self.assertIn('[FAIL] e2e-teardown', out.getvalue())
                    self.assertIn('hookrelay-dashboard-e2e-0123abcd', out.getvalue())
                    if code:
                        self.assertIn('network is in use', out.getvalue())

    def test_givenReportDirectories_whenChecked_thenOnlyBelowFrontendBuildOrTheTempDirectory(self):
        temp = Path(tempfile.gettempdir())
        cases = ((e2e.FRONTEND / 'build' / 'reports' / 'playwright', True), (temp / 'hookrelay-e2e-reports', True),
                 (e2e.FRONTEND / 'build', False), (e2e.FRONTEND / 'build' / '..' / 'src', False), (e2e.ROOT, False),
                 (Path('.'), False), (Path.home(), False), (temp, False), (Path('/'), False))
        for path, expected in cases:
            with self.subTest(path=str(path)):
                # When / Then
                self.assertIs(expected, e2e.report_dir_allowed(path))

    def test_givenReportDirectoryOutsideTheBounds_whenRun_thenRefusedBeforeAnythingIsDeleted(self):
        with tempfile.TemporaryDirectory(dir=e2e.ROOT) as directory:
            # Given: a directory with a file, outside frontend/build and the temp directory
            keep = Path(directory) / 'keep.txt'
            keep.write_text('keep')
            args = mock.Mock(playwright_image=e2e.PLAYWRIGHT_IMAGE, frontend_dir=str(e2e.FRONTEND), report_dir=directory)

            # When
            with mock.patch.object(e2e, 'installed_playwright', return_value='1.65.2'), \
                    mock.patch.object(e2e, 'load_verify_compose_prod'), contextlib.redirect_stdout(io.StringIO()) as out:
                status = e2e.run(args)

            # Then
            self.assertEqual(2, status)
            self.assertIn('--report-dir', out.getvalue())
            self.assertTrue(keep.is_file())

    def test_givenBackend401Phase_whenOverrideRendered_thenOnlyTheBackendAudienceChanges(self):
        # When
        override = json.loads(e2e.backend_override())

        # Then
        self.assertEqual({'services': {'backend': {'environment': {'HOOKRELAY_OIDC_AUDIENCE': e2e.MISMATCHED_AUDIENCE}}}},
                         override)
        self.assertNotEqual('hookrelay-api', e2e.MISMATCHED_AUDIENCE)

    # ==================== REPORTS AND LOGS ====================

    def test_givenPlaywrightJunitReport_whenTotalled_thenOverallAndPerProjectCounts(self):
        with tempfile.TemporaryDirectory() as directory:
            # Given
            path = Path(directory) / 'junit.xml'
            path.write_text(JUNIT)

            # When
            overall, per_project = e2e.junit_totals(path)
            ran_specs = e2e.junit_suites(path)

        # Then
        self.assertEqual({'tests': 4, 'failures': 1, 'errors': 0, 'skipped': 1}, overall)
        self.assertEqual({'tests': 2, 'failures': 1, 'errors': 0, 'skipped': 0}, per_project['chromium'])
        self.assertEqual({'tests': 2, 'failures': 0, 'errors': 0, 'skipped': 1}, per_project['firefox'])
        self.assertEqual({'chromium': ('auth.spec.ts',), 'firefox': ('auth.spec.ts',)}, ran_specs)

    def test_givenExpectedSpecs_whenPhaseJudged_thenSpecMismatchFails(self):
        clean = {'tests': 2, 'failures': 0, 'errors': 0, 'skipped': 0}
        self.assertTrue(e2e.phase_verdict(0, {'firefox': clean}, 2, ('firefox',),
                                          ran_specs={'firefox': ('a.spec.ts',)}, expected_specs=('a.spec.ts',))[0])
        passed, detail = e2e.phase_verdict(0, {'firefox': clean}, 2, ('firefox',),
                                           ran_specs={'firefox': ('b.spec.ts',)}, expected_specs=('a.spec.ts',))
        self.assertFalse(passed)
        self.assertIn("['b.spec.ts']", detail)

    # ==================== E2E SHARDS ====================

    def _write_e2e_tree(self, root, specs, plan_text):
        e2e_dir = Path(root) / 'e2e'
        e2e_dir.mkdir(parents=True)
        for name, content in specs.items():
            target = e2e_dir / name
            target.parent.mkdir(parents=True, exist_ok=True)
            target.write_text(content, encoding='utf-8')
        if plan_text is not None:
            (Path(root) / 'e2e-shards.txt').write_text(plan_text, encoding='utf-8')

    def test_givenValidShardPlan_whenChecked_thenCatchAllGetsRemainingSpecsAndCountsSplitCleanly(self):
        specs = {
            'a.spec.ts': "test('givenA_whenB_thenC', async () => {});\n",
            'b.spec.ts': "test('givenD_whenE_thenF', async () => {});\ntest('givenG_whenH_thenI', { tag: '@backend-401' }, async () => {});\n",
            'c.spec.ts': "test('givenJ_whenK_thenL', async () => {});\n",
        }
        with tempfile.TemporaryDirectory() as directory:
            self._write_e2e_tree(directory, specs, 'shards 2\n1 a.spec.ts # note\n')
            problems, count, planned = e2e.check_shard_plan(directory)

            self.assertEqual([], problems)
            self.assertEqual(2, count)
            self.assertEqual({1: ('a.spec.ts',), 2: ('b.spec.ts', 'c.spec.ts')}, planned)
            self.assertEqual({'main': 1, 'backend-401': 0}, e2e.expected_tests(Path(directory) / 'e2e', planned[1]))
            self.assertEqual({'main': 2, 'backend-401': 1}, e2e.expected_tests(Path(directory) / 'e2e', planned[2]))
            self.assertEqual(('b.spec.ts', 'c.spec.ts'), e2e.phase_specs(Path(directory) / 'e2e', planned[2], 'main'))
            self.assertEqual(('b.spec.ts',), e2e.phase_specs(Path(directory) / 'e2e', planned[2], 'backend-401'))

    def test_givenBrokenShardPlans_whenChecked_thenEachDefectRejected(self):
        specs = {
            'a.spec.ts': "test('givenA_whenB_thenC', async () => {});\n",
            'b.spec.ts': "test('givenD_whenE_thenF', async () => {});\n",
        }
        cases = {
            'missing plan file': (specs, None, 'missing shard plan'),
            'missing shards header': (specs, '1 a.spec.ts\n', 'no "shards N"'),
            'only one shard': (specs, 'shards 1\n', 'at least 2'),
            'duplicate shards header': (specs, 'shards 2\nshards 2\n1 a.spec.ts\n', 'second "shards"'),
            'shard 0': (specs, 'shards 2\n0 a.spec.ts\n', 'must be in 1..1'),
            'assigned to catch-all shard': (specs, 'shards 2\n2 a.spec.ts\n', 'must be in 1..1'),
            'unknown spec': (specs, 'shards 2\n1 nope.spec.ts\n', 'unknown spec'),
            'path in spec': (specs, 'shards 2\n1 e2e/a.spec.ts\n', 'plain *.spec.ts'),
            'duplicate spec': (specs, 'shards 2\n1 a.spec.ts\n1 a.spec.ts\n', 'already assigned'),
            'empty explicit shard': (specs, 'shards 3\n1 a.spec.ts\n', 'shard 2 has no spec files'),
            'empty catch-all shard': (specs, 'shards 2\n1 a.spec.ts\n1 b.spec.ts\n', 'shard 2 has no spec files'),
            'spec with zero tests': ({**specs, 'empty.spec.ts': '// helper comment\n'}, 'shards 2\n1 empty.spec.ts\n',
                                     'has no declared tests'),
            'nested spec directory': ({**specs, 'sub/c.spec.ts': "test('givenX_whenY_thenZ', async () => {});\n"},
                                      'shards 2\n1 a.spec.ts\n', 'nested *.spec.ts'),
            'catch-all spec with a double-quoted test': ({**specs, 'c.spec.ts': 'test("givenX_whenY_thenZ", async () => {});\n'},
                                                         'shards 2\n1 a.spec.ts\n', 'c.spec.ts: 0 counted test declaration(s) of 1'),
            'catch-all spec with only skipped tests': ({**specs, 'c.spec.ts': "test.skip('givenX_whenY_thenZ', async () => {});\n"},
                                                       'shards 2\n1 a.spec.ts\n', 'c.spec.ts: 0 counted test declaration(s) of 1'),
            'spec with one uncounted test among counted ones': (
                {**specs, 'c.spec.ts': "test('givenX_whenY_thenZ', async () => {});\ntest('notBdd', async () => {});\n"},
                'shards 2\n1 a.spec.ts\n', 'c.spec.ts: 1 counted test declaration(s) of 2'),
        }
        for label, (tree_specs, plan_text, fragment) in cases.items():
            with self.subTest(case=label), tempfile.TemporaryDirectory() as directory:
                self._write_e2e_tree(directory, tree_specs, plan_text)
                problems, _, _ = e2e.check_shard_plan(directory)
                self.assertTrue(any(fragment in p for p in problems), f'{label}: {problems}')

    def test_givenInvalidShardNumber_whenRun_thenRefusedBeforeTouchingReportDir(self):
        with tempfile.TemporaryDirectory(dir=e2e.ROOT) as directory:
            target = Path(directory) / 'report'
            target.mkdir()
            keep = target / 'keep.txt'
            keep.write_text('keep')
            with tempfile.TemporaryDirectory() as front_dir:
                self._write_e2e_tree(front_dir, {
                    'a.spec.ts': "test('givenA_whenB_thenC', async () => {});\n",
                    'b.spec.ts': "test('givenD_whenE_thenF', async () => {});\n",
                }, 'shards 2\n1 a.spec.ts\n')
                for bad_shard in (0, 3):
                    with self.subTest(shard=bad_shard):
                        args = mock.Mock(playwright_image=e2e.PLAYWRIGHT_IMAGE, frontend_dir=front_dir,
                                         report_dir=str(target), shard=bad_shard)
                        with mock.patch.object(e2e, 'installed_playwright', return_value='1.65.2'), \
                                mock.patch.object(e2e, 'load_verify_compose_prod'), \
                                mock.patch.object(e2e, 'report_dir_allowed', return_value=True), \
                                contextlib.redirect_stdout(io.StringIO()) as out:
                            status = e2e.run(args)
                        self.assertEqual(2, status)
                        self.assertIn('--shard', out.getvalue())
                        self.assertTrue(keep.is_file())

    def test_givenFixtureShardPlan_whenCheckShardsRun_thenPrintsExactShardAndTotalLines(self):
        # Given: three specs, one of them with a backend-401 test, and a plan assigning a.spec.ts to shard 1
        specs = {
            'a.spec.ts': "test('givenA_whenB_thenC', async () => {});\n",
            'b.spec.ts': "test('givenD_whenE_thenF', async () => {});\ntest('givenG_whenH_thenI', { tag: '@backend-401' }, async () => {});\n",
            'c.spec.ts': "test('givenJ_whenK_thenL', async () => {});\n",
        }
        with tempfile.TemporaryDirectory() as directory:
            self._write_e2e_tree(directory, specs, 'shards 2\n1 a.spec.ts\n')

            # When
            with contextlib.redirect_stdout(io.StringIO()) as out:
                status = e2e.main(['--check-shards', '--frontend-dir', directory])

        # Then: the exact summary, so a wrong per-shard or total count fails here
        self.assertEqual(0, status)
        self.assertEqual(['shard 1: 1 specs, 1 main, 0 backend-401', 'shard 2: 2 specs, 2 main, 1 backend-401',
                          'Every one of the 3 spec files (3 main, 1 backend-401 tests) is in exactly one of 2 shards.'],
                         out.getvalue().splitlines())

    def test_givenShardArguments_whenMainCalled_thenCheckShardsOrShardPassedToRun(self):
        # The expected summary comes from the repository's own plan, so a rebalance does not break this test.
        _, count, planned = e2e.check_shard_plan(REPOSITORY / 'frontend')
        counts = {shard: e2e.expected_tests(REPOSITORY / 'frontend' / 'e2e', planned[shard]) for shard in planned}
        with contextlib.redirect_stdout(io.StringIO()) as out:
            status = e2e.main(['--check-shards'])
        self.assertEqual(0, status)
        for shard, phase_counts in counts.items():
            self.assertIn(f"shard {shard}: {len(planned[shard])} specs, {phase_counts['main']} main, "
                          f"{phase_counts['backend-401']} backend-401", out.getvalue())
        self.assertIn(f'is in exactly one of {count} shards', out.getvalue())

        with mock.patch.object(e2e, 'run', return_value=0) as run, \
                mock.patch.object(e2e.shutil, 'which', return_value='/usr/bin/docker'):
            status = e2e.main(['--project', 'firefox', '--shard', '1'])
        self.assertEqual(0, status)
        self.assertEqual(1, run.call_args.args[0].shard)
        self.assertEqual(['firefox'], run.call_args.args[0].projects)

    def test_givenRepositoryShardPlan_whenChecked_thenPartitionCoversWholeSuiteWithoutOverlap(self):
        # When
        problems, count, planned = e2e.check_shard_plan(REPOSITORY / 'frontend')

        # Then: every *.spec.ts under frontend/e2e/ belongs to exactly one shard and totals equal the full suite
        self.assertEqual([], problems)
        self.assertEqual(3, count)
        e2e_dir = REPOSITORY / 'frontend' / 'e2e'
        expected_files = sorted(path.name for path in e2e_dir.glob('*.spec.ts'))
        assigned = [name for shard in range(1, count + 1) for name in planned[shard]]
        self.assertEqual(expected_files, sorted(assigned))
        self.assertEqual(len(expected_files), len(set(assigned)))
        full = e2e.expected_tests(e2e_dir)
        by_shard = [e2e.expected_tests(e2e_dir, planned[shard]) for shard in range(1, count + 1)]
        for phase in ('main', 'backend-401'):
            self.assertEqual(full[phase], sum(counts[phase] for counts in by_shard))
            # Check assertions in phase matches cleanly: no empty phase_specs list in an active phase
            for shard in range(1, count + 1):
                if by_shard[shard - 1][phase] > 0:
                    self.assertTrue(e2e.phase_specs(e2e_dir, planned[shard], phase))

    def test_givenJunitOutcomes_whenPhaseJudged_thenOnlyACompleteRunWithoutSkipsPasses(self):
        clean = {'tests': 13, 'failures': 0, 'errors': 0, 'skipped': 0}
        cases = {
            'complete': (0, {'chromium': clean, 'firefox': clean}, True),
            'exit status 1': (1, {'chromium': clean, 'firefox': clean}, False),
            'a skipped test': (0, {'chromium': clean, 'firefox': dict(clean, skipped=1)}, False),
            'a failure': (0, {'chromium': dict(clean, failures=1), 'firefox': clean}, False),
            'an error': (0, {'chromium': clean, 'firefox': dict(clean, errors=1)}, False),
            'firefox missing': (0, {'chromium': dict(clean, tests=26)}, False),
            'a third project': (0, {'chromium': clean, 'firefox': clean, 'webkit': clean}, False),
            'one test fewer': (0, {'chromium': clean, 'firefox': dict(clean, tests=12)}, False),
            'no report': (0, {}, False),
        }
        for label, (code, per_project, expected) in cases.items():
            with self.subTest(case=label):
                # When
                passed, detail = e2e.phase_verdict(code, per_project, 13)

                # Then
                self.assertIs(expected, passed, detail)

    def test_givenOneSelectedProject_whenPhaseJudged_thenExactlyThatProjectMustRunCompletely(self):
        clean = {'tests': 13, 'failures': 0, 'errors': 0, 'skipped': 0}
        cases = {
            'chromium alone, complete': (('chromium',), 0, {'chromium': clean}, True),
            'firefox alone, complete': (('firefox',), 0, {'firefox': clean}, True),
            'the other browser instead': (('chromium',), 0, {'firefox': clean}, False),
            'both browsers for one selected': (('firefox',), 0, {'chromium': clean, 'firefox': clean}, False),
            'one test fewer': (('firefox',), 0, {'firefox': dict(clean, tests=12)}, False),
            'a skipped test': (('chromium',), 0, {'chromium': dict(clean, skipped=1)}, False),
            'a failure': (('firefox',), 0, {'firefox': dict(clean, failures=1)}, False),
            'exit status 1': (('chromium',), 1, {'chromium': clean}, False),
            'no report': (('chromium',), 0, {}, False),
        }
        for label, (projects, code, per_project, expected) in cases.items():
            with self.subTest(case=label):
                # When
                passed, detail = e2e.phase_verdict(code, per_project, 13, projects)

                # Then
                self.assertIs(expected, passed, detail)
                if expected:
                    self.assertEqual(f'13 test(s) in each of {projects[0]}', detail)

    def test_givenSpecFiles_whenExpectedTestsCounted_thenMainAndBackend401PerBrowser(self):
        with tempfile.TemporaryDirectory() as directory:
            # Given: one-line and multi-line declarations, one inside a describe block, one tagged
            (Path(directory) / 'a.spec.ts').write_text(
                "test('givenA_whenB_thenC', async () => {});\n"
                "test.describe('group', () => {\n  test('givenD_whenE_thenF', async () => {});\n});\n"
                "test(\n  'givenG_whenH_thenI',\n  { tag: '@backend-401' },\n  async () => {},\n);\n")
            (Path(directory) / 'b.spec.ts').write_text("test('givenJ_whenK_thenL', async ({\n  page,\n}) => {});\n")
            (Path(directory) / 'support.ts').write_text("test('givenNotASpec_whenX_thenY', async () => {});\n")

            # When
            counts = e2e.expected_tests(directory)

        # Then
        self.assertEqual({'main': 3, 'backend-401': 1}, counts)

    def test_givenRepositorySuite_whenExpectedTestsCounted_thenTheDocumentationNamesTheTotal(self):
        # When
        counts = e2e.expected_tests(REPOSITORY / 'frontend' / 'e2e')

        # Then: the counts the harness demands per browser, and the total the documentation states
        total = counts['main'] + counts['backend-401']
        self.assertEqual({'main': 110, 'backend-401': 1}, counts)
        readme = (REPOSITORY / 'frontend' / 'README.md').read_text(encoding='utf-8')
        self.assertIn(f'({total} tests, each in Chromium and Firefox)', readme)
        self.assertIn(f"`e2e/*.spec.ts`: {counts['main']} and {counts['backend-401']} per browser)", readme)
        architecture = ' '.join((REPOSITORY / 'docs' / 'architecture.md').read_text(encoding='utf-8').split())
        backend_401 = {1: 'one'}.get(counts['backend-401'], str(counts['backend-401']))
        self.assertIn(f"({counts['main']} tests per browser in the main phase and {backend_401} in the backend-401 "
                      f'phase, Chromium and Firefox)', architecture)

    def test_givenMainPhaseLogs_whenBackendRecreated_thenEveryServiceLogCapturedBeforeTheRecreate(self):
        # Given: the recreate discards the main phase's backend log
        events = []
        live = mock.Mock(command=['docker', 'compose'], environment={})

        def compose(*arguments, **_):
            events.append(('logs', arguments[-1]))
            return subprocess.CompletedProcess([], 0, f'{arguments[-1]} log of the main phase', '')

        def recreate(command, **_):
            events.append(('recreate', command[-1]))
            return subprocess.CompletedProcess(command, 0, '', '')

        live.compose.side_effect = compose
        captured = {}

        # When
        with mock.patch.object(e2e.subprocess, 'run', side_effect=recreate):
            recreated = e2e.recreate_backend(live, Path('/t/compose.backend-401.yml'), ('caddy', 'backend'), captured)

        # Then
        self.assertEqual(0, recreated.returncode)
        self.assertEqual([('logs', 'caddy'), ('logs', 'backend'), ('recreate', 'backend')], events)
        self.assertEqual({'caddy (main phase)': 'caddy log of the main phase',
                          'backend (main phase)': 'backend log of the main phase'}, captured)

    def test_givenTokenOnlyInTheMainPhaseCapture_whenScanned_thenLeakNamedWithItsPhase(self):
        # Given
        token = 'eyJhbGciOiJSUzI1NiJ9.eyJzdWIiOiIxMjM0NTY3ODkwIn0.c2lnbmF0dXJl'
        captured = {'backend (main phase)': f'Bearer {token}', 'backend (end of run)': 'started'}

        # When / Then
        self.assertEqual([('a token (JWS)', 'backend (main phase)')], e2e.log_leaks(captured, {}))

    def test_givenLogsWithASecretOrAToken_whenScanned_thenLeaksNamed(self):
        # Given
        token = 'eyJhbGciOiJSUzI1NiJ9.eyJzdWIiOiIxMjM0NTY3ODkwIn0.c2lnbmF0dXJl'
        texts = {'frontend': 'ready\n', 'caddy': f'{{"uri":"/auth/callback","Authorization":"Bearer {token}"}}',
                 'backend': 'started with password s3cr3t-value'}

        # When
        leaks = e2e.log_leaks(texts, {'test user first password': 's3cr3t-value', 'empty value': ''})

        # Then
        self.assertEqual([('test user first password', 'backend'), ('a token (JWS)', 'caddy')], leaks)
        self.assertEqual([], e2e.log_leaks({'frontend': 'ready'}, {'secret': 'absent'}))

    def test_givenSigningSecretEncodedInAccessLogUri_whenScanned_thenLeakNamed(self):
        # Given: a signing secret with '+', '/' and '=' that an access log, a form body and a redirect
        # wrote percent-encoded, upper- and lower-case, or form-encoded
        secret = 'whsec_AQ+DBAUG/wgJCgsMDQ4PEBESExQVFhcYGRobHB0eHyA='
        texts = {'caddy': '{"uri":"/projects?s=whsec_AQ%2BDBAUG%2FwgJCgsMDQ4PEBESExQVFhcYGRobHB0eHyA%3D"}',
                 'frontend': 'location: /x?s=whsec_AQ%2bDBAUG%2fwgJCgsMDQ4PEBESExQVFhcYGRobHB0eHyA%3d',
                 'backend': 'started', 'receiver': 'POST /hook/ok 200'}

        # When
        leaks = e2e.log_leaks(texts, {'secret 1 created by a test': secret})

        # Then
        self.assertEqual([('secret 1 created by a test', 'caddy'), ('secret 1 created by a test', 'frontend')], leaks)
        self.assertEqual([secret, 'whsec_AQ%2BDBAUG%2FwgJCgsMDQ4PEBESExQVFhcYGRobHB0eHyA%3D',
                          'whsec_AQ%2bDBAUG%2fwgJCgsMDQ4PEBESExQVFhcYGRobHB0eHyA%3d'], e2e.encoded_forms(secret))

    def test_givenSpaceInValue_whenFormsListed_thenFormEncodingWithPlusIncluded(self):
        # Given / When / Then
        self.assertIn('two+words%3D', e2e.encoded_forms('two words='))
        self.assertIn('two%20words%3D', e2e.encoded_forms('two words='))

    def test_givenReceiverRequestLogFiles_whenCollected_thenEachFileForTheLogScan(self):
        with tempfile.TemporaryDirectory() as directory:
            # Given
            (Path(directory) / 'requests.log').write_text('POST /hook/ok\n')
            (Path(directory) / 'nested').mkdir()

            # When / Then: the files only; a missing directory gives nothing
            self.assertEqual({'receiver request log requests.log': 'POST /hook/ok\n'}, e2e.request_log_texts(directory))
            self.assertEqual({}, e2e.request_log_texts(Path(directory) / 'absent'))

    def test_givenRunningContainer_whenLogMirrored_thenFileHoldsTheWholeLogAndIsReplaced(self):
        with tempfile.TemporaryDirectory() as directory:
            # Given: a fake docker whose logs grow between two copies
            root = Path(directory)
            (root / 'docker').write_text('#!/usr/bin/env bash\ncat "$(dirname "$0")/log"\necho stderr-line >&2\n')
            (root / 'docker').chmod(0o755)
            (root / 'log').write_text('line one\n')
            path = root / 'caddy.log'
            previous = os.environ['PATH']
            os.environ['PATH'] = f'{root}{os.pathsep}{previous}'
            try:
                mirror = e2e.LogMirror('caddy0123', path)

                # When
                mirror.copy()
                first = path.read_text()
                (root / 'log').write_text('line one\nline two\n')
                mirror.copy()
            finally:
                os.environ['PATH'] = previous

            # Then
            self.assertEqual('line one\nstderr-line\n', first)
            self.assertEqual('line one\nline two\nstderr-line\n', path.read_text())
            self.assertFalse((root / 'caddy.log.partial').exists())


if __name__ == '__main__':
    unittest.main()
