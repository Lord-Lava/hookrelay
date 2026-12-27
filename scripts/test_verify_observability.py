"""Unit tests for the pure helpers of scripts/verify-observability.py (remediation step R6.3).

The repository tests check the committed alert rules, runbooks, dashboards and observability
configuration; the fixture tests prove that each check rejects what it must. No Docker.
"""
import importlib.util
import json
import re
import tempfile
import unittest
from pathlib import Path

spec = importlib.util.spec_from_file_location(
    'verify_observability', Path(__file__).with_name('verify-observability.py'))
observability = importlib.util.module_from_spec(spec)
spec.loader.exec_module(observability)

URL = observability.RUNBOOK_URL_PREFIX


def read(path):
    return Path(path).read_text(encoding='utf-8')


def repository_rules():
    return observability.load_rules(read(observability.RULES_FILE))


def repository_dashboards():
    paths = sorted(observability.DASHBOARD_DIR.glob('*.json'))
    return {path.name: json.loads(read(path)) for path in paths}


def alert(name, severity, **labels):
    """The label set of a firing alert as Alertmanager receives it."""
    return {'alertname': name, 'severity': severity, **labels}


def runbook(sections, diagnosis='```sql\nSELECT status, count(*) FROM deliveries GROUP BY 1;\n```'):
    parts = ['# Example\n']
    for section in sections:
        parts.append(f'## {section}\n\n' + (diagnosis if section == 'Diagnosis' else 'Text.') + '\n')
    return '\n'.join(parts)


def rule(alert='HookRelayExample', severity='warning', runbook_url=URL + 'backend-down.md'):
    return {'alert': alert, 'expr': 'up == 0', 'for': '5m', 'labels': {'severity': severity},
            'annotations': {'summary': 's', 'description': 'd', 'runbook_url': runbook_url}}


class RepositoryRulesTest(unittest.TestCase):

    # ==================== ALERT RULE TESTS ====================

    def test_given_rules_file_when_cross_checked_then_every_runbook_exists(self):
        # Given
        rules = repository_rules()

        # When
        problems = observability.rule_problems(rules, observability.RUNBOOK_DIR)

        # Then
        self.assertGreaterEqual(len(rules), 24)
        self.assertEqual([], problems)
        for item in rules:
            name = observability.runbook_name(item['annotations']['runbook_url'])
            self.assertTrue((observability.RUNBOOK_DIR / name).is_file(), item['alert'])

    def test_given_rules_file_when_inspected_then_every_rule_has_severity_and_runbook_url(self):
        # Given
        rules = repository_rules()

        # When
        severities = {item['alert']: item.get('labels', {}).get('severity') for item in rules}
        urls = {item['alert']: item.get('annotations', {}).get('runbook_url') for item in rules}

        # Then
        self.assertTrue(rules)
        for alert, severity in severities.items():
            self.assertIn(severity, observability.SEVERITIES, alert)
            self.assertTrue(urls[alert].startswith(URL), alert)
        self.assertEqual({'hookrelay', 'hookrelay-email'}, {item['group'] for item in rules})

    def test_given_rules_file_when_inspected_then_alert_labels_carry_no_tenant_data(self):
        # Given
        rules = repository_rules()

        # When
        labels = {key for item in rules for key in item.get('labels', {})}

        # Then
        self.assertEqual({'severity'}, labels)
        for item in rules:
            self.assertIsNone(observability.TENANT_WORDS.search(item['expr']), item['alert'])

    def test_given_rules_test_file_when_parsed_then_covers_every_named_scenario(self):
        # Given
        document = observability.parse_yaml(read(observability.RULES_TEST_FILE))

        # When
        names = {test['name'] for test in document['tests']}

        # Then
        self.assertEqual(['../hookrelay.rules.yml'], document['rule_files'])
        self.assertLessEqual({
            'givenBackendTargetDownForThreeMinutes_whenEvaluated_thenHookRelayTargetDownFires',
            'givenBrokerConnectedZeroForThreeMinutes_whenEvaluated_thenHookRelayBrokerDisconnectedFires',
            'givenOutboxOldestAgeAboveNineHundredSeconds_whenEvaluated_thenCriticalFiresAndWarningFires',
            'givenDispatchLagAboveThreeHundredSeconds_whenEvaluated_thenCriticalFires',
            'givenWorkerRejectionIncrease_whenEvaluated_thenCriticalFiresImmediately',
            'givenHikariTimeoutIncrease_whenEvaluated_thenCriticalFires',
            'givenHealthySeries_whenEvaluated_thenOnlyTheHeartbeatFires',
            'givenNoSeries_whenEvaluatedAtAnyTime_thenHookRelayAlertingHeartbeatFiresAsInfo',
        }, names)

    def test_given_healthy_scenario_when_inspected_then_asserts_every_alert_silent_but_the_heartbeat(self):
        # Given
        document = observability.parse_yaml(read(observability.RULES_TEST_FILE))
        healthy = next(test for test in document['tests']
                       if test['name'] == 'givenHealthySeries_whenEvaluated_thenOnlyTheHeartbeatFires')

        # When
        silent = {case['alertname'] for case in healthy['alert_rule_test']
                  if case.get('exp_alerts') == []}
        firing = {case['alertname'] for case in healthy['alert_rule_test'] if case.get('exp_alerts')}

        # Then: a healthy system fires exactly the always-firing heartbeat (ADR-040)
        alerts = {item['alert'] for item in repository_rules()}
        self.assertEqual({'HookRelayAlertingHeartbeat'}, observability.ALWAYS_FIRING)
        self.assertLessEqual(observability.ALWAYS_FIRING, alerts)
        self.assertEqual(alerts - observability.ALWAYS_FIRING, silent)
        self.assertEqual(observability.ALWAYS_FIRING, firing)

    def test_given_heartbeat_rule_when_inspected_then_always_fires_as_info_and_only_the_email_failure_inhibits_it(self):
        # Given
        rule = next(item for item in repository_rules() if item['alert'] == 'HookRelayAlertingHeartbeat')
        config = observability.parse_yaml(read(observability.ALERTMANAGER_CONFIG))

        # When
        rules = config['inhibit_rules']

        # Then: no alert in progress silences it, except HookRelayAlertEmailFailing (decision 47 of
        # ADR-040), which holds the Healthchecks.io check down while alert email fails. A target list with
        # the catch-all HookRelay.+ must exclude both alerts of the alert path, and no other list may name
        # the heartbeat.
        self.assertEqual('vector(1)', rule['expr'].strip())
        self.assertNotIn('for', rule)
        self.assertEqual('info', rule['labels']['severity'])
        for item in rules:
            matchers = item['target_matchers']
            with self.subTest(matchers=matchers):
                if 'alertname=~"HookRelay.+"' in matchers:
                    exclusions = [matcher for matcher in matchers if matcher.startswith('alertname!~"')]
                    self.assertTrue(any('HookRelayAlertingHeartbeat' in matcher for matcher in exclusions))
                    self.assertTrue(any('HookRelayAlertEmailFailing' in matcher for matcher in exclusions))
                elif any('HookRelayAlertingHeartbeat' in matcher for matcher in matchers):
                    self.assertEqual((['alertname="HookRelayAlertEmailFailing"'], ['alertname="HookRelayAlertingHeartbeat"']),
                                     (item['source_matchers'], matchers))
        self.assertEqual(1, sum(any('HookRelayAlertingHeartbeat' in matcher for matcher in item['target_matchers']
                                    if not matcher.startswith('alertname!~'))
                                and 'alertname=~"HookRelay.+"' not in item['target_matchers'] for item in rules))

    def test_given_email_failure_rule_when_inspected_then_reads_alertmanagers_failed_email_notifications_for_ten_minutes(self):
        # Given
        rule = next(item for item in repository_rules() if item['alert'] == 'HookRelayAlertEmailFailing')

        # Then: decision 47 of ADR-040; a single failed notification never satisfies the for clause
        self.assertEqual('sum(increase(alertmanager_notifications_failed_total{job="alertmanager", integration="email"}[10m])) > 0',
                         rule['expr'].strip())
        self.assertEqual('10m', rule['for'])
        self.assertEqual('critical', rule['labels']['severity'])
        self.assertTrue(rule['annotations']['runbook_url'].endswith('incident-response.md#alert-email-failing-healthchecksio-fail'))

    # ==================== RUNBOOK TESTS ====================

    def test_given_runbook_stub_when_parsed_then_has_the_seven_canonical_sections_in_order(self):
        for name in observability.RUNBOOK_STUBS:
            with self.subTest(runbook=name):
                # Given
                text = read(observability.RUNBOOK_DIR / name)

                # When
                problems = observability.runbook_problems(name, text)

                # Then
                self.assertEqual([], problems)
                self.assertEqual(list(observability.RUNBOOK_SECTIONS),
                                 observability.runbook_sections(text))

    def test_given_secrets_runbook_when_parsed_then_has_the_seven_canonical_sections_in_order(self):
        for name in observability.RUNBOOKS_ADDED_BY_R84:
            with self.subTest(runbook=name):
                # Given
                text = read(observability.RUNBOOK_DIR / name)

                # When
                problems = observability.runbook_problems(name, text)

                # Then
                self.assertEqual([], problems)
                self.assertEqual(list(observability.RUNBOOK_SECTIONS),
                                 observability.runbook_sections(text))

    def test_given_keycloak_runbook_when_parsed_then_has_the_seven_canonical_sections_in_order(self):
        for name in observability.RUNBOOKS_ADDED_BY_A1:
            with self.subTest(runbook=name):
                # Given
                text = read(observability.RUNBOOK_DIR / name)

                # When
                problems = observability.runbook_problems(name, text)

                # Then
                self.assertEqual([], problems)
                self.assertEqual(list(observability.RUNBOOK_SECTIONS),
                                 observability.runbook_sections(text))

    def test_given_unlock_runbook_when_parsed_then_has_the_seven_canonical_sections_in_order(self):
        for name in observability.RUNBOOKS_ADDED_BY_R84B:
            with self.subTest(runbook=name):
                # Given
                text = read(observability.RUNBOOK_DIR / name)

                # When
                problems = observability.runbook_problems(name, text)

                # Then
                self.assertEqual([], problems)
                self.assertEqual(list(observability.RUNBOOK_SECTIONS),
                                 observability.runbook_sections(text))

    def test_given_index_without_r84b_marker_on_the_unlock_runbook_when_cross_checked_then_problem(self):
        # Given
        readme = read(observability.RUNBOOK_DIR / 'README.md').replace('| yes | written by R8.4b |', '| yes | complete |')

        # When
        problems = observability.index_problems(readme, repository_rules())

        # Then
        self.assertIn('README: host-unlock.md is not linked and marked "written by R8.4b"', problems)

    def test_given_index_without_dd5_marker_on_the_docs_deploy_runbook_when_cross_checked_then_problem(self):
        # Given: the row of the developer documentation's deploy and rollback runbook without its marker
        readme = read(observability.RUNBOOK_DIR / 'README.md').replace('| no | written by DD.5 |', '| no | complete |')

        # When
        problems = observability.index_problems(readme, repository_rules())

        # Then
        self.assertIn('README: docs-site-deploy-rollback.md is not linked and marked "written by DD.5"', problems)

    def test_given_index_without_mw5_marker_on_a_marketing_runbook_when_cross_checked_then_problem(self):
        # Given: the row of the marketing site's secrets runbook without its marker
        readme = read(observability.RUNBOOK_DIR / 'README.md').replace('| no | written by MW.5 |', '| no | complete |')

        # When
        problems = observability.index_problems(readme, repository_rules())

        # Then
        self.assertIn('README: marketing-waitlist-secrets.md is not linked and marked "written by MW.5"', problems)

    def test_given_production_waitlist_runbook_when_checked_then_seven_sections_and_marked_not_done(self):
        for name in observability.RUNBOOKS_ADDED_BY_MW6:
            with self.subTest(runbook=name):
                # Given
                text = read(observability.RUNBOOK_DIR / name)

                # When
                problems = observability.runbook_problems(name, text)

                # Then
                self.assertEqual([], problems)
                self.assertIn('NOT DONE', text)

    def test_given_index_without_mw6_marker_on_the_production_runbook_when_cross_checked_then_problem(self):
        # Given
        readme = read(observability.RUNBOOK_DIR / 'README.md').replace('| no | written by MW.6', '| no | complete')

        # When
        problems = observability.index_problems(readme, repository_rules())

        # Then
        self.assertIn('README: marketing-waitlist-production.md is not linked and marked "written by MW.6"', problems)

    def test_given_waitlist_shutdown_runbook_when_checked_then_seven_sections_marked_not_done_and_indexed(self):
        for name in observability.RUNBOOKS_ADDED_BY_MW8:
            with self.subTest(runbook=name):
                # Given
                text = read(observability.RUNBOOK_DIR / name)
                readme = read(observability.RUNBOOK_DIR / 'README.md').replace('| no | written by MW.8', '| no | complete')

                # When
                problems = observability.runbook_problems(name, text)
                unmarked = observability.index_problems(readme, repository_rules())

                # Then
                self.assertEqual([], problems)
                self.assertIn('NOT DONE', text)
                self.assertIn(f'README: {name} is not linked and marked "written by MW.8"', unmarked)

    def test_given_index_without_a1_marker_on_a_keycloak_runbook_when_cross_checked_then_problem(self):
        # Given
        readme = read(observability.RUNBOOK_DIR / 'README.md').replace(
            'database lost (restore) | yes (step A.9) | written by A.1 |',
            'database lost (restore) | yes (step A.9) | complete |')

        # When
        problems = observability.index_problems(readme, repository_rules())

        # Then
        self.assertIn('README: keycloak-outage.md is not linked and marked "written by A.1"', problems)

    def test_given_index_without_link_to_a_secrets_runbook_when_cross_checked_then_problem(self):
        # Given: the row of the rotation runbook as R6.3 left it, unlinked and "added by R8.4"
        readme = read(observability.RUNBOOK_DIR / 'README.md').replace(
            '| [`signing-master-key-rotation.md`](signing-master-key-rotation.md) |',
            '| `signing-master-key-rotation.md` |')

        # When
        problems = observability.index_problems(readme, repository_rules())

        # Then
        self.assertIn('README: signing-master-key-rotation.md is not linked and marked "written by R8.4"',
                      problems)

    def test_given_runbook_index_when_cross_checked_then_lists_every_canonical_file(self):
        # Given
        readme = read(observability.RUNBOOK_DIR / 'README.md')

        # When
        problems = observability.index_problems(readme, repository_rules())

        # Then
        self.assertEqual([], problems)
        self.assertEqual(33, len(observability.CANONICAL_RUNBOOKS))

    def test_given_runbook_directory_when_listed_then_holds_exactly_the_stubs_and_index(self):
        # Given
        directory = observability.RUNBOOK_DIR

        # When
        files = {path.name for path in directory.glob('*.md')}

        # Then: the 21 runbooks of R6.3, the two secrets runbooks of R8.4, the two Keycloak runbooks of
        # step A.1, the unlock runbook of R8.4b, the email delivery runbook of E5 and the index
        self.assertEqual(set(observability.CANONICAL_RUNBOOKS) | {'README.md'}, files)

    # ==================== DASHBOARD TESTS ====================

    def test_given_dashboard_json_when_parsed_then_every_panel_has_prometheus_expr_and_uid(self):
        # Given
        dashboards = repository_dashboards()

        # When
        uids = {dashboard['uid'] for dashboard in dashboards.values()}

        # Then
        self.assertEqual(set(observability.DASHBOARD_UIDS), uids)
        for name, dashboard in dashboards.items():
            with self.subTest(dashboard=name):
                self.assertEqual([], observability.dashboard_problems(name, dashboard))
                self.assertGreaterEqual(len(observability.dashboard_expressions(dashboard)), 10)

    def test_given_dashboard_json_when_inspected_then_no_tenant_variables(self):
        for name, dashboard in repository_dashboards().items():
            with self.subTest(dashboard=name):
                # Given
                variables = dashboard.get('templating', {}).get('list', [])

                # When
                bound = [variable for variable in variables
                         if observability.TENANT_WORDS.search(json.dumps(variable))]

                # Then
                self.assertEqual([], bound)
                self.assertEqual([], variables)

    # ==================== CONFIGURATION TESTS ====================

    def test_given_compose_file_when_inspected_then_observability_images_are_pinned_and_profiled(self):
        # Given
        text = read(observability.COMPOSE_FILE)

        for service in observability.OBSERVABILITY_SERVICES:
            with self.subTest(service=service):
                # When
                image = observability.compose_image(text, service)

                # Then
                self.assertRegex(image, observability.PINNED_IMAGE)
                self.assertEqual(['observability'], observability.compose_profiles(text, service))
        for service in ('postgres', 'rabbitmq', 'rabbitmq-definitions', 'backend'):
            self.assertEqual([], observability.compose_profiles(text, service))

    def test_given_compose_file_when_inspected_then_only_loopback_observability_ports(self):
        # Given
        text = read(observability.COMPOSE_FILE)
        expected = {'prometheus': '"127.0.0.1:9091:9090"', 'grafana': '"127.0.0.1:3000:3000"',
                    'alertmanager': '"127.0.0.1:9093:9093"'}

        for service, port in expected.items():
            # When
            published = [line.strip()[2:] for line in observability.compose_service_block(text, service)
                         if re.fullmatch(r'      - "[0-9.:]+"', line)]

            # Then
            self.assertEqual([port], published, service)
        self.assertNotIn('9090:9090', text)
        self.assertNotIn(':9090"', '\n'.join(observability.compose_service_block(text, 'backend')))

    def test_givenAlertmanagerStatus_whenHeartbeatReceiverRead_thenOnlyANoIntegrationReceiverIsEmpty(self):
        # Given: config.original of /api/v2/status as Alertmanager reports it
        cases = {
            'no integration': ('route:\n  receiver: ticket\nreceivers:\n- name: page\n  webhook_configs: []\n'
                               '- name: heartbeat\n- name: ticket\n  webhook_configs: []\ntemplates: []\n', ''),
            'a webhook': ('receivers:\n- name: page\n- name: heartbeat\n  webhook_configs:\n  - url_file: x\n',
                          '  webhook_configs:\n  - url_file: x'),
            'no heartbeat receiver': ('receivers:\n- name: page\n- name: ticket\n', None),
            # "heartbeat-fail" is a receiver of its own (decision 47), never the heartbeat's block
            'only the failure signal': ('receivers:\n- name: page\n- name: heartbeat-fail\n  webhook_configs: []\n', None),
        }
        for label, (original, expected) in cases.items():
            with self.subTest(label):
                # When / Then
                self.assertEqual(expected, observability.heartbeat_receiver_block(original))

    def test_givenAlertmanagerStatus_whenFailureSignalReceiverRead_thenItsOwnBlockIsReturned(self):
        # Given
        original = ('receivers:\n- name: heartbeat\n  webhook_configs:\n  - url_file: x\n- name: heartbeat-fail\n'
                    'templates: []\n')

        # When / Then
        self.assertEqual('', observability.heartbeat_receiver_block(original, 'heartbeat-fail'))
        self.assertEqual('  webhook_configs:\n  - url_file: x', observability.heartbeat_receiver_block(original))
        self.assertEqual(('heartbeat', 'heartbeat-fail'), observability.PING_RECEIVERS)

    def test_given_alertmanager_config_when_parsed_then_routes_by_severity_with_seven_inhibition_rules(self):
        # Given
        text = read(observability.ALERTMANAGER_CONFIG)

        # When
        receivers = re.findall(r'^  - name: (\S+)$', text, re.M)
        sources = re.findall(r'source_matchers: \[alertname="(\w+)"\]', text)

        # Then
        self.assertEqual(['page', 'ticket', 'heartbeat', 'heartbeat-fail'], receivers)
        # The live check expects exactly these (the image-smoke job's failure on PR #95's head)
        self.assertEqual(sorted(receivers), sorted(observability.LOCAL_RECEIVERS))
        self.assertNotIn('placeholder', text.replace('placeholder receiver', ''))
        self.assertEqual(['HookRelayHostLocked', 'HookRelayTargetDown', 'HookRelayBrokerDisconnected',
                          'HookRelayDbPoolTimeouts', 'HookRelayAlertEmailFailing',
                          'HookRelayEmailQuotaOrBudgetExhausted', 'HookRelayEmailProviderAuthFailing'], sources)
        self.assertEqual(7, len(observability.parse_yaml(text)['inhibit_rules']))
        # Step R8.4b: the locked host is the cause, so TargetDown must not silence it (mutual
        # inhibition would silence both); asserted on the parsed rules, not the text (PR #51 review,
        # CodeRabbit nitpick), so a commented-out rule does not count.
        rules = {rule['source_matchers'][0]: rule['target_matchers']
                 for rule in observability.parse_yaml(text)['inhibit_rules']}
        # ADR-040: neither silences the always-firing HookRelayAlertingHeartbeat, and since decision 47 neither
        # silences HookRelayAlertEmailFailing (it reports that this very page was not delivered).
        self.assertEqual(['alertname=~"HookRelay.+"',
                          'alertname!~"HookRelayHostLocked|HookRelayAlertingHeartbeat|HookRelayAlertEmailFailing"'],
                         rules['alertname="HookRelayHostLocked"'])
        self.assertEqual(['alertname=~"HookRelay.+"',
                          'alertname!~"HookRelayTargetDown|HookRelayHostLocked|HookRelayAlertingHeartbeat|HookRelayAlertEmailFailing"'],
                         rules['alertname="HookRelayTargetDown"'])
        self.assertEqual(['alertname="HookRelayAlertingHeartbeat"'], rules['alertname="HookRelayAlertEmailFailing"'])
        self.assertIn('matchers: [severity="critical"]', text)
        self.assertIn('matchers: [severity=~"warning|info"]', text)
        self.assertIn('group_by: [alertname]', text)
        self.assertNotRegex(re.sub(r'(?m)^\s*#.*$', '', text), r'https?://')  # receivers read their URL from a file at send time

    def test_given_alertmanager_routing_when_parsed_then_the_heartbeat_has_its_own_first_route_with_steady_pings(self):
        # Given
        routes = observability.parse_yaml(read(observability.ALERTMANAGER_CONFIG))['route']['routes']

        # When
        first, failing, others = routes[0], routes[1], routes[2:]

        # Then: ADR-040, first so no severity route ever mails it, one ping every 4 to 5 minutes; decision
        # 47, the email failure's /fail signal before the severity routes as well, repeated as often
        self.assertEqual(['alertname="HookRelayAlertingHeartbeat"'], first['matchers'])
        self.assertEqual('heartbeat', first['receiver'])
        self.assertEqual(('10s', '1m', '4m'), (first['group_wait'], first['group_interval'], first['repeat_interval']))
        self.assertEqual(['alertname="HookRelayAlertEmailFailing"'], failing['matchers'])
        self.assertEqual('heartbeat-fail', failing['receiver'])
        self.assertEqual(('10s', '1m', '4m'), (failing['group_wait'], failing['group_interval'], failing['repeat_interval']))
        self.assertEqual(['page', 'ticket'], [route['receiver'] for route in others])
        self.assertNotIn('continue', first)
        self.assertNotIn('continue', failing)

    # ==================== INHIBITION TESTS (amtool tests routes only) ====================

    def test_given_email_hold_firing_when_inhibition_evaluated_then_email_queue_age_alerts_silenced(self):
        # Given: a quota or budget hold and a refused key both make the queue age by design
        config = observability.parse_yaml(read(observability.ALERTMANAGER_CONFIG))
        holds = (alert('HookRelayEmailQuotaOrBudgetExhausted', 'warning'),
                 alert('HookRelayEmailProviderAuthFailing', 'critical'))
        ages = (alert('HookRelayEmailQueueAgeWarning', 'warning'), alert('HookRelayEmailQueueAgeCritical', 'critical'))

        for hold in holds:
            for age in ages:
                with self.subTest(source=hold['alertname'], target=age['alertname']):
                    # When
                    silencing = observability.inhibiting_rules(config, age, [hold, *ages])

                    # Then
                    self.assertEqual([[f'alertname="{hold["alertname"]}"']],
                                     [rule['source_matchers'] for rule in silencing])

    def test_given_email_hold_firing_when_inhibition_evaluated_then_other_email_alerts_still_notify(self):
        # Given: a hold explains a late queue only, not an outage, a growing queue, a failed message
        # or the other hold, so those keep notifying
        config = observability.parse_yaml(read(observability.ALERTMANAGER_CONFIG))
        targets = (alert('HookRelayEmailQuotaOrBudgetExhausted', 'warning'),
                   alert('HookRelayEmailProviderAuthFailing', 'critical'),
                   alert('HookRelayEmailProviderUnavailable', 'warning'),
                   alert('HookRelayEmailQueueGrowth', 'warning'), alert('HookRelayEmailFailures', 'warning'),
                   alert('HookRelaySchedulerLoopStalled', 'critical', loop='email'))
        firing = [*targets, alert('HookRelayEmailQueueAgeWarning', 'warning'),
                  alert('HookRelayEmailQueueAgeCritical', 'critical')]

        for target in targets:
            with self.subTest(target=target['alertname']):
                # When
                silencing = observability.inhibiting_rules(config, target, firing)

                # Then
                self.assertEqual([], silencing)

    def test_given_no_email_hold_when_inhibition_evaluated_then_email_queue_age_alerts_notify(self):
        # Given: an outage or a stalled loop is no hold, so the late queue still pages
        config = observability.parse_yaml(read(observability.ALERTMANAGER_CONFIG))
        ages = (alert('HookRelayEmailQueueAgeWarning', 'warning'), alert('HookRelayEmailQueueAgeCritical', 'critical'))
        firing = [*ages, alert('HookRelayEmailProviderUnavailable', 'warning'),
                  alert('HookRelayEmailQueueGrowth', 'warning'),
                  alert('HookRelaySchedulerLoopStalled', 'critical', loop='email')]

        for age in ages:
            with self.subTest(target=age['alertname']):
                # When
                silencing = observability.inhibiting_rules(config, age, firing)

                # Then
                self.assertEqual([], silencing)

    def test_given_alert_email_failing_with_email_alerts_when_inhibition_evaluated_then_each_rule_keeps_to_its_targets(self):
        # Given: decision 47's failure signal and the transactional email alerts (ADR-041) fire together,
        # as when the Resend team that alert email and the backend share is exhausted or down
        config = observability.parse_yaml(read(observability.ALERTMANAGER_CONFIG))
        failing = alert('HookRelayAlertEmailFailing', 'critical')
        heartbeat = alert('HookRelayAlertingHeartbeat', 'info')
        holds = (alert('HookRelayEmailQuotaOrBudgetExhausted', 'warning'),
                 alert('HookRelayEmailProviderAuthFailing', 'critical'))
        others = (alert('HookRelayEmailProviderUnavailable', 'warning'), alert('HookRelayEmailQueueGrowth', 'warning'),
                  alert('HookRelayEmailFailures', 'warning'))
        ages = (alert('HookRelayEmailQueueAgeWarning', 'warning'), alert('HookRelayEmailQueueAgeCritical', 'critical'))
        firing = [failing, heartbeat, *holds, *others, *ages]

        # When / Then: the failure signal holds back the heartbeat, through its own rule only
        self.assertEqual([['alertname="HookRelayAlertEmailFailing"']],
                         [rule['source_matchers'] for rule in observability.inhibiting_rules(config, heartbeat, firing)])
        # no email alert silences the failure signal, and the failure signal silences no email alert
        for target in (failing, *holds, *others):
            with self.subTest(target=target['alertname']):
                self.assertEqual([], observability.inhibiting_rules(config, target, firing))
        # the email holds silence the email queue-age alerts, each through its own rule
        for age in ages:
            with self.subTest(target=age['alertname']):
                self.assertEqual([[f'alertname="{hold["alertname"]}"'] for hold in holds],
                                 [rule['source_matchers'] for rule in observability.inhibiting_rules(config, age, firing)])

    def test_given_locked_host_or_target_down_when_inhibition_evaluated_then_symptoms_silenced_one_way(self):
        # Given: the existing rules, evaluated the same way (steps R8.4b and R8.6)
        config = observability.parse_yaml(read(observability.ALERTMANAGER_CONFIG))
        locked, down = alert('HookRelayHostLocked', 'critical'), alert('HookRelayTargetDown', 'critical')
        age = alert('HookRelayEmailQueueAgeCritical', 'critical')

        # When / Then
        self.assertTrue(observability.inhibiting_rules(config, down, [locked, down]))
        self.assertEqual([], observability.inhibiting_rules(config, locked, [locked, down]))
        self.assertTrue(observability.inhibiting_rules(config, age, [down, age]))
        self.assertTrue(observability.inhibiting_rules(config, age, [locked, age]))

    def test_given_prometheus_config_when_parsed_then_scrapes_backend_rabbitmq_and_alerts(self):
        # Given
        config = observability.parse_yaml(read(observability.PROMETHEUS_CONFIG))

        # When
        jobs = {job['job_name']: job for job in config['scrape_configs']}

        # Then: decision 47, Alertmanager's own metrics feed HookRelayAlertEmailFailing locally too
        self.assertEqual({'hookrelay-backend', 'prometheus', 'rabbitmq', 'alertmanager'}, set(jobs))
        self.assertEqual([{'targets': ['alertmanager:9093']}], jobs['alertmanager']['static_configs'])
        backend = jobs['hookrelay-backend']
        self.assertEqual('/actuator/prometheus', backend['metrics_path'])
        self.assertEqual([{'targets': ['backend:9090']}], backend['static_configs'])
        self.assertEqual({'family': ['queue_coarse_metrics']}, jobs['rabbitmq']['params'])
        self.assertEqual(['/etc/prometheus/alerts/*.yml'], config['rule_files'])
        self.assertEqual([{'static_configs': [{'targets': ['alertmanager:9093']}]}],
                         config['alerting']['alertmanagers'])

    def test_given_grafana_provisioning_when_parsed_then_datasource_uid_is_prometheus(self):
        # Given
        datasources = observability.parse_yaml(
            read(observability.GRAFANA_DIR / 'provisioning' / 'datasources' / 'prometheus.yml'))
        providers = observability.parse_yaml(
            read(observability.GRAFANA_DIR / 'provisioning' / 'dashboards' / 'hookrelay.yml'))

        # When
        datasource = datasources['datasources'][0]
        provider = providers['providers'][0]

        # Then
        self.assertEqual(('prometheus', 'http://prometheus:9090', True),
                         (datasource['uid'], datasource['url'], datasource['isDefault']))
        self.assertEqual('15s', datasource['jsonData']['timeInterval'])
        self.assertEqual('/var/lib/grafana/dashboards', provider['options']['path'])
        self.assertFalse(provider['allowUiUpdates'])


class HelperTest(unittest.TestCase):

    def setUp(self):
        self.directory = tempfile.TemporaryDirectory()
        self.runbooks = Path(self.directory.name)
        (self.runbooks / 'backend-down.md').write_text(
            runbook(observability.RUNBOOK_SECTIONS).replace(
                '## Trigger\n\nText.', '## Trigger\n\nHookRelayExample'), encoding='utf-8')

    def tearDown(self):
        self.directory.cleanup()

    # ==================== INHIBITION EVALUATION TESTS ====================

    def test_given_matchers_when_matched_then_regex_is_anchored_and_a_missing_label_is_empty(self):
        # Given
        labels = alert('HookRelayEmailQueueAgeWarning', 'warning')

        # When / Then
        self.assertTrue(observability.matches(['alertname=~"HookRelayEmailQueueAge.+"'], labels))
        self.assertFalse(observability.matches(['alertname=~"HookRelayEmailQueueAge"'], labels))
        self.assertFalse(observability.matches(['alertname=~"QueueAgeWarning"'], labels))
        self.assertTrue(observability.matches(['alertname!~"HookRelayTargetDown|HookRelayHostLocked"'], labels))
        self.assertTrue(observability.matches(['loop=""', 'severity!="critical"'], labels))
        self.assertFalse(observability.matches(['alertname="HookRelayEmailQueueAgeWarning"', 'severity="critical"'],
                                               labels))
        self.assertEqual(('summary', '=', 'say "hi"'), observability.parse_matcher(r'summary="say \"hi\""'))

    def test_given_unsupported_matcher_when_parsed_then_rejected(self):
        for text in ('alertname=HookRelayTargetDown', 'alertname=="x"', '{alertname="x"}', None):
            with self.subTest(text=text):
                # When / Then
                with self.assertRaises(ValueError):
                    observability.parse_matcher(text)

    def test_given_equal_labels_when_values_differ_then_not_inhibited(self):
        # Given
        config = {'inhibit_rules': [{'source_matchers': ['alertname="Source"'],
                                     'target_matchers': ['alertname="Target"'], 'equal': ['instance']}]}
        target = alert('Target', 'warning', instance='a')

        # When / Then
        self.assertEqual([], observability.inhibiting_rules(config, target, [alert('Source', 'critical', instance='b')]))
        self.assertTrue(observability.inhibiting_rules(config, target, [alert('Source', 'critical', instance='a')]))
        self.assertEqual([], observability.inhibiting_rules(config, target, [target]))

    def test_given_alert_matching_both_sides_when_evaluated_then_it_does_not_silence_itself(self):
        # Given
        config = {'inhibit_rules': [{'source_matchers': ['alertname=~"HookRelay.+"'],
                                     'target_matchers': ['alertname=~"HookRelay.+"']}]}
        target = alert('HookRelayTargetDown', 'critical')

        # When / Then
        self.assertEqual([], observability.inhibiting_rules(config, target, [target]))

    # ==================== RULE CHECK TESTS ====================

    def test_given_valid_rule_when_cross_checked_then_no_problem(self):
        # Given
        rules = [rule()]

        # When
        problems = observability.rule_problems(rules, self.runbooks)

        # Then
        self.assertEqual([], problems)

    def test_given_rule_defects_when_cross_checked_then_each_is_reported(self):
        cases = {
            'severity': (rule(severity='page'), 'labels.severity'),
            'missing runbook': (rule(runbook_url=URL + 'disk-full.md'), 'does not exist'),
            'foreign url': (rule(runbook_url='https://example.org/runbook.md'), 'must start with'),
            'non-canonical': (rule(runbook_url=URL + 'other.md'), 'canonical runbook set'),
            'not in trigger': (rule(alert='HookRelayOther'), 'Trigger section'),
        }
        for label, (item, expected) in cases.items():
            with self.subTest(case=label):
                # When
                problems = observability.rule_problems([item], self.runbooks)

                # Then
                self.assertTrue(any(expected in problem for problem in problems), problems)

    def test_given_rule_linking_a_keycloak_runbook_when_cross_checked_then_no_problem(self):
        # Given: step A.9's console alerts link the runbooks written by step A.1
        (self.runbooks / 'keycloak-outage.md').write_text(
            runbook(observability.RUNBOOK_SECTIONS).replace(
                '## Trigger\n\nText.', '## Trigger\n\nHookRelayConsoleExample'), encoding='utf-8')
        rules = [rule(alert='HookRelayConsoleExample', runbook_url=URL + 'keycloak-outage.md')]

        # When
        problems = observability.rule_problems(rules, self.runbooks)

        # Then
        self.assertIn('keycloak-outage.md', observability.RUNBOOKS_ADDED_BY_A1)
        self.assertEqual([], problems)

    def test_given_duplicate_alert_when_cross_checked_then_reported(self):
        # Given
        rules = [rule(), rule()]

        # When
        problems = observability.rule_problems(rules, self.runbooks)

        # Then
        self.assertIn('rule HookRelayExample: duplicate alert name', problems)

    def test_given_rule_file_with_unparsed_rule_when_loaded_then_fails(self):
        # Given
        text = 'groups:\n  - name: g\n    rules:\n      - alert: A\n        expr: up == 0\n' \
               '      - record: r\n        expr: up\n'

        # When / Then
        with self.assertRaises(observability.YamlSubsetError):
            observability.load_rules(text)

    # ==================== RUNBOOK CHECK TESTS ====================

    def test_given_runbook_defects_when_checked_then_each_is_reported(self):
        sections = observability.RUNBOOK_SECTIONS
        cases = {
            'order': (runbook(sections[1:2] + sections[0:1] + sections[2:]), 'in order'),
            'missing section': (runbook(sections[:-1]), 'in order'),
            'bind placeholder': (runbook(sections, '```sql\nSELECT 1 FROM deliveries WHERE id = ?;\n```'),
                                 'bind placeholder'),
            'named parameter': (runbook(sections, '```sql\nSELECT 1 WHERE id = :delivery_id;\n```'),
                                'bind placeholder'),
            'no query': (runbook(sections, 'Look at the logs.'), 'no promql, sql or shell'),
            'value to fill in': (runbook(sections, "```shell\ndocker compose logs <service>\n```"),
                                 'value to fill in'),
            'template token': (runbook(sections).replace('Text.', 'Ask {{ owner }}.', 1),
                               'template residue'),
            'todo': (runbook(sections).replace('Text.', 'TODO write this.', 1), 'template residue'),
            'manual update': (runbook(sections, "```sql\nUPDATE deliveries SET status = 'PENDING';\n```"),
                              'never a runbook action'),
        }
        for label, (text, expected) in cases.items():
            with self.subTest(case=label):
                # When
                problems = observability.runbook_problems('example.md', text)

                # Then
                self.assertTrue(any(expected in problem for problem in problems), problems)

    def test_given_casts_and_psql_meta_commands_when_checked_then_not_placeholders(self):
        # Given
        text = runbook(observability.RUNBOOK_SECTIONS,
                       "```sql\nSELECT now()::text, '10:00' WHERE status = 'PENDING';\n```")

        # When
        problems = observability.runbook_problems('example.md', text)

        # Then
        self.assertEqual([], problems)

    def test_given_headings_inside_code_fence_when_parsed_then_ignored(self):
        # Given
        text = runbook(observability.RUNBOOK_SECTIONS, '```shell\n## not a heading\necho ok\n```')

        # When
        sections = observability.runbook_sections(text)

        # Then
        self.assertEqual(list(observability.RUNBOOK_SECTIONS), sections)
        self.assertEqual([('shell', '## not a heading\necho ok')],
                         observability.code_blocks(text))

    # ==================== DASHBOARD CHECK TESTS ====================

    def test_given_dashboard_defects_when_checked_then_each_is_reported(self):
        def stat_panel(range=False, instant=True, base='orange'):
            steps = [{'color': 'green', 'value': 0}, {'color': 'red', 'value': 1}]
            if base is not None:
                steps.insert(0, {'color': base, 'value': None})
            return {'type': 'stat', 'title': 'Paused',
                    'fieldConfig': {'defaults': {'thresholds': {'mode': 'absolute', 'steps': steps}}},
                    'targets': [{'refId': 'A', 'datasource': {'uid': 'prometheus'},
                                 'expr': 'hookrelay_fanout_paused', 'range': range, 'instant': instant}]}

        def dashboard(**changes):
            panel = {'id': 1, 'type': 'timeseries', 'title': 'Ingest',
                     'datasource': {'type': 'prometheus', 'uid': 'prometheus'},
                     'targets': [{'refId': 'A', 'datasource': {'uid': 'prometheus'},
                                  'expr': 'sum(rate(hookrelay_events_ingested_total[$__rate_interval]))'}]}
            panel.update(changes.pop('panel', {}))
            value = {'uid': 'x', 'title': 'HookRelay / X', 'tags': ['hookrelay'], 'refresh': '30s',
                     'templating': {'list': []}, 'panels': [panel]}
            value.update(changes)
            return value
        cases = {
            'datasource': (dashboard(panel={'datasource': {'uid': 'other'}}), 'datasource uid'),
            'fixed window': (dashboard(panel={'targets': [{'refId': 'A', 'datasource': {'uid': 'prometheus'},
                                                           'expr': 'rate(up[5m])'}]}), '[5m]'),
            'tenant variable': (dashboard(templating={'list': [{'name': 'project', 'query': 'label_values(project_id)'}]}),
                                'tenant data'),
            'no expr': (dashboard(panel={'targets': [{'refId': 'A', 'datasource': {'uid': 'prometheus'}}]}),
                        'has no expr'),
            'refresh': (dashboard(refresh='5s'), '15 s guard'),
            'tag': (dashboard(tags=[]), 'tags must include'),
            'stat range query': (dashboard(panel=stat_panel(range=True, instant=False)),
                                 'must be an instant query'),
            'stat no data green': (dashboard(panel=stat_panel(base='green')), 'must not be green'),
            'stat no base step': (dashboard(panel=stat_panel(base=None)), 'must not be green'),
        }
        self.assertEqual([], observability.dashboard_problems('ok.json', dashboard()))
        self.assertEqual([], observability.dashboard_problems('ok.json', dashboard(panel=stat_panel())))
        for label, (value, expected) in cases.items():
            with self.subTest(case=label):
                # When
                problems = observability.dashboard_problems('x.json', value)

                # Then
                self.assertTrue(any(expected in problem for problem in problems), problems)

    def test_given_row_with_nested_panels_when_flattened_then_expressions_included(self):
        # Given
        dashboard = {'panels': [{'id': 1, 'type': 'row', 'panels': [
            {'id': 2, 'type': 'stat', 'title': 'Paused', 'targets': [{'expr': 'max(hookrelay_fanout_paused)'}]}]}]}

        # When
        expressions = observability.dashboard_expressions(dashboard)

        # Then
        self.assertEqual([('Paused', 'max(hookrelay_fanout_paused)')], expressions)

    # ==================== PROMQL TESTS ====================

    def test_given_expression_when_names_extracted_then_functions_labels_and_keywords_excluded(self):
        # Given
        expr = ('(time() - hookrelay_scheduler_loop_last_success_seconds > 120) and on (job, instance) '
                '(time() - process_start_time_seconds > 120) or histogram_quantile(0.95, sum by (le) '
                '(rate(hookrelay_delivery_attempt_duration_seconds_bucket{outcome="SUCCEEDED"}[5m])))')

        # When
        names = observability.promql_metric_names(expr)

        # Then
        self.assertEqual({'hookrelay_scheduler_loop_last_success_seconds', 'process_start_time_seconds',
                          'hookrelay_delivery_attempt_duration_seconds_bucket'}, names)

    def test_given_grafana_intervals_when_translated_then_prometheus_can_evaluate(self):
        # Given
        expr = 'rate(up[$__rate_interval])'

        # When
        translated = observability.grafana_to_promql(expr)

        # Then
        self.assertEqual('rate(up[1m])', translated)

    # ==================== YAML SUBSET TESTS ====================

    def test_given_yaml_subset_when_parsed_then_structures_and_block_scalars_read(self):
        # Given
        text = ('# comment\nroot:\n  name: hookrelay  # trailing\n  list:\n    - alpha\n    - "be:ta"\n'
                '  flow: ["a:1", b]\n  folded: >-\n    one\n    two\n  literal: |\n    x\n      y\n'
                '  items:\n    - key: 1\n      other: \'it\'\'s\'\n  empty: {}\n')

        # When
        value = observability.parse_yaml(text)

        # Then
        self.assertEqual({'root': {'name': 'hookrelay', 'list': ['alpha', 'be:ta'], 'flow': ['a:1', 'b'],
                                   'folded': 'one two', 'literal': 'x\n  y\n',
                                   'items': [{'key': 1, 'other': "it's"}], 'empty': {}}}, value)

    def test_given_unsupported_yaml_when_parsed_then_rejected(self):
        for text in ('a: b: c\n', 'a: {b: 1}\n', 'a:\n\tb: 1\n', 'a: 1\na: 2\n', 'a: [[1]]\n'):
            with self.subTest(text=text):
                with self.assertRaises(observability.YamlSubsetError):
                    observability.parse_yaml(text)

    # ==================== COMPOSE ISOLATION TESTS ====================

    def test_given_resolved_compose_when_isolated_then_names_and_ports_are_disposable(self):
        # Given
        config = {
            'name': 'hookrelay',
            'networks': {'hookrelay': {'name': 'hookrelay_hookrelay', 'driver': 'bridge'}},
            'volumes': {'postgres_data': {'name': 'hookrelay_postgres_data'}},
            'services': {
                'postgres': {'image': 'postgres', 'ports': [{'target': 5432, 'published': '5432'}]},
                'backend': {'build': {'context': '.'}, 'ports': [{'target': 8080, 'published': '8080'}]},
                'prometheus': {'image': 'p', 'profiles': ['observability'],
                               'ports': [{'target': 9090, 'published': '9091', 'host_ip': '127.0.0.1'}]}}}

        # When
        isolated = observability.isolate(config, 'hookrelay-review:local',
                                         {'backend': [8080], 'prometheus': [9090]})

        # Then
        self.assertNotIn('name', isolated)
        self.assertEqual({'driver': 'bridge'}, isolated['networks']['hookrelay'])
        self.assertEqual({}, isolated['volumes']['postgres_data'])
        self.assertNotIn('ports', isolated['services']['postgres'])
        self.assertEqual(['127.0.0.1::8080'], isolated['services']['backend']['ports'])
        self.assertEqual('hookrelay-review:local', isolated['services']['backend']['image'])
        self.assertNotIn('build', isolated['services']['backend'])
        self.assertEqual(['127.0.0.1::9090'], isolated['services']['prometheus']['ports'])
        self.assertNotIn('profiles', isolated['services']['prometheus'])
        self.assertEqual('hookrelay', config['name'], 'the input is not modified')

    def test_given_resolved_compose_with_keycloak_when_isolated_then_keycloak_is_left_out(self):
        # Given: the local stack's Keycloak (step A.1), which nothing in the stack depends on
        config = {'services': {
            'backend': {'build': {'context': '.'}},
            'keycloak': {'build': {'context': './deploy/keycloak'},
                         'ports': [{'target': 8080, 'published': '8180', 'host_ip': '127.0.0.1'}]}}}

        # When
        isolated = observability.isolate(config, 'hookrelay-review:local', {'backend': [8080]})

        # Then
        self.assertEqual({'backend'}, set(isolated['services']))
        self.assertIn('keycloak', config['services'], 'the input is not modified')

    def test_given_published_ports_when_checked_then_private_and_non_loopback_ports_reported(self):
        # Given
        config = {'services': {
            'backend': {'ports': [{'target': 9090, 'published': '9090', 'host_ip': '127.0.0.1'}]},
            'grafana': {'ports': [{'target': 3000, 'published': '3000', 'host_ip': '0.0.0.0'}]},
            'alertmanager': {'ports': [{'target': 9093, 'published': '9093', 'host_ip': '127.0.0.1'}]}}}

        # When
        problems = observability.published_port_problems(config)

        # Then
        self.assertIn('backend publishes the private management port 9090', problems)
        self.assertIn('grafana publishes 3000 beyond loopback (0.0.0.0)', problems)
        self.assertFalse(any(problem.startswith('alertmanager') for problem in problems))


if __name__ == '__main__':
    unittest.main()
