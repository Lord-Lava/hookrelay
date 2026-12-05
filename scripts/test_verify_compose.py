"""Unit tests for the pure helpers of scripts/verify-compose.py (remediation step R7.3).

The signature tests use the known-answer vectors of docs/receiving-webhooks.md section 8, which
HmacSha256WebhookSignerTest (R1.3) pins for the production signer: the smoke's independent
verifier and the signer must agree on the same inputs. No Docker.
"""
import importlib.util
import io
import ipaddress
import json
import tempfile
import unittest
from datetime import UTC, datetime, timedelta
from pathlib import Path

spec = importlib.util.spec_from_file_location('verify_compose', Path(__file__).with_name('verify-compose.py'))
verify_compose = importlib.util.module_from_spec(spec)
spec.loader.exec_module(verify_compose)

K1_STANDARD = 'whsec_AQIDBAUGBwgJCgsMDQ4PEBESExQVFhcYGRobHB0eHyA='
K1_LEGACY_URL_SAFE = 'whsec_AQIDBAUGBwgJCgsMDQ4PEBESExQVFhcYGRobHB0eHyA'
K2_STANDARD = 'whsec_4OHi4+Tl5ufo6err7O3u7/Dx8vP09fb3+Pn6+/z9/v8='
K2_STANDARD_UNPADDED = 'whsec_4OHi4+Tl5ufo6err7O3u7/Dx8vP09fb3+Pn6+/z9/v8'
K2_LEGACY_URL_SAFE = 'whsec_4OHi4-Tl5ufo6err7O3u7_Dx8vP09fb3-Pn6-_z9_v8'
WEBHOOK_ID = 'aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa'
TIMESTAMP = '1735689600'
VECTOR_A_BODY = b'{"eventType":"test.created","data":{}}'
VECTOR_B_BODY = (b'{"eventId":"0f8fad5b-d9cb-469f-a165-70867728950e","eventType":"order.created",'
                 b'"createdAt":"2024-12-31T00:00:00Z","data":{"amount":"10.00","currency":"EUR"}}')
VECTOR_A_SIGNATURE = 'v1,16nTrJofVUP1fmPZadIRyOyQcdlPgblX/ZCzXSM4BPc='
VECTOR_B_SIGNATURE = 'v1,2p98YlZF9tFBn6BvFh/QzxANxb+pXs80YrQfw+U01L0='
VECTOR_A_K2_SIGNATURE = 'v1,Gf6U1FvVzbMA7ckOwY1nL5R1N5kZG/MlPrbA1EM8YQE='
NOW = int(TIMESTAMP)


def headers(signature, webhook_id=WEBHOOK_ID, timestamp=TIMESTAMP):
    return {'webhook-id': webhook_id, 'webhook-timestamp': timestamp, 'webhook-signature': signature}


# The image configuration backend/Dockerfile produces (docker image inspect --format '{{json .Config}}').
PROBE = ("exec 3<>/dev/tcp/127.0.0.1/9090 && printf 'GET /actuator/health/liveness HTTP/1.0\\r\\n"
         "Host: localhost\\r\\n\\r\\n' >&3 && head -n 1 <&3 | tr -d '\\r' | grep -Eq '^HTTP/1\\.[01] 200( |$)'")
REVISION = '0123456789abcdef0123456789abcdef01234567'


def image_config(**overrides):
    config = {'User': '10001:app',
              'Healthcheck': {'Test': ['CMD', 'bash', '-c', PROBE], 'Interval': 15000000000},
              'Labels': {'org.opencontainers.image.revision': REVISION,
                         'org.opencontainers.image.source': 'https://github.com/Lord-Lava/hookrelay'}}
    config.update(overrides)
    return config


def e2e_settings():
    return {'subnet': '11.111.0.0/24', 'receiver_address': '11.111.0.10', 'ip_range': '11.111.0.128/25',
            'user': '1001:118', 'receiver_script': Path('/repo/scripts/smoke-receiver.py'),
            'cert': Path('/tmp/x/tls/receiver.crt'), 'key': Path('/tmp/x/tls/receiver.key'),
            'log_dir': Path('/tmp/x/receiver-log'), 'truststore': Path('/tmp/x/tls/truststore.p12')}


class SignatureVerificationTest(unittest.TestCase):

    # ==================== KNOWN-ANSWER VECTOR TESTS ====================

    def test_given_known_answer_vector_when_verifying_signature_then_accepted(self):
        vectors = [('A, K1 standard', K1_STANDARD, VECTOR_A_BODY, VECTOR_A_SIGNATURE),
                   ('B, K1 standard', K1_STANDARD, VECTOR_B_BODY, VECTOR_B_SIGNATURE),
                   ('A, K1 legacy URL-safe', K1_LEGACY_URL_SAFE, VECTOR_A_BODY, VECTOR_A_SIGNATURE),
                   ('A, K2 standard', K2_STANDARD, VECTOR_A_BODY, VECTOR_A_K2_SIGNATURE),
                   ('A, K2 legacy URL-safe', K2_LEGACY_URL_SAFE, VECTOR_A_BODY, VECTOR_A_K2_SIGNATURE)]
        for label, secret, body, signature in vectors:
            with self.subTest(label):
                # Given
                received = headers(signature)

                # When
                accepted = verify_compose.verify_webhook_signature(secret, received, body, now=NOW)
                computed = 'v1,' + verify_compose.webhook_signature(
                    verify_compose.decode_secret(secret), WEBHOOK_ID, TIMESTAMP, body)

                # Then
                self.assertTrue(accepted)
                self.assertEqual(signature, computed)

    def test_given_signature_list_with_unknown_version_when_verifying_then_v1_item_accepted(self):
        # Given: a future dual signature puts other versions next to v1 (receiving-webhooks.md 5)
        received = headers('v2,bm90LWEtc2lnbmF0dXJl ' + VECTOR_A_SIGNATURE)

        # When
        accepted = verify_compose.verify_webhook_signature(K1_STANDARD, received, VECTOR_A_BODY, now=NOW)

        # Then
        self.assertTrue(accepted)

    # ==================== TAMPER TESTS ====================

    def test_given_tampered_body_or_timestamp_when_verifying_signature_then_rejected(self):
        cases = [
            ('tampered body', headers(VECTOR_A_SIGNATURE), VECTOR_A_BODY.replace(b'{}', b'{"x":1}'), NOW),
            ('tampered timestamp', headers(VECTOR_A_SIGNATURE, timestamp='1735689601'), VECTOR_A_BODY, NOW),
            ('tampered webhook-id', headers(VECTOR_A_SIGNATURE, webhook_id=WEBHOOK_ID.replace('a', 'b', 1)),
             VECTOR_A_BODY, NOW),
            ('stale timestamp', headers(VECTOR_A_SIGNATURE), VECTOR_A_BODY, NOW + 301),
            ('future timestamp', headers(VECTOR_A_SIGNATURE), VECTOR_A_BODY, NOW - 301),
            ('only an unknown version', headers('v2,' + VECTOR_A_SIGNATURE[3:]), VECTOR_A_BODY, NOW),
            ('missing signature', {'webhook-id': WEBHOOK_ID, 'webhook-timestamp': TIMESTAMP}, VECTOR_A_BODY, NOW),
            ('non-numeric timestamp', headers(VECTOR_A_SIGNATURE, timestamp='17356896OO'), VECTOR_A_BODY, NOW),
        ]
        for label, received, body, now in cases:
            with self.subTest(label):
                # When
                accepted = verify_compose.verify_webhook_signature(K1_STANDARD, received, body, now=now)

                # Then
                self.assertFalse(accepted)

    def test_given_other_endpoint_secret_when_verifying_signature_then_rejected(self):
        # Given
        received = headers(VECTOR_A_SIGNATURE)

        # When
        accepted = verify_compose.verify_webhook_signature(K2_STANDARD, received, VECTOR_A_BODY, now=NOW)

        # Then
        self.assertFalse(accepted)

    def test_given_timestamp_at_tolerance_boundary_when_verifying_then_accepted(self):
        for now in (NOW + 300, NOW - 300):
            with self.subTest(now=now):
                # When
                accepted = verify_compose.verify_webhook_signature(
                    K1_STANDARD, headers(VECTOR_A_SIGNATURE), VECTOR_A_BODY, now=now)

                # Then
                self.assertTrue(accepted)


class SecretDecodingTest(unittest.TestCase):

    # ==================== DECODING TESTS ====================

    def test_given_url_safe_and_standard_base64_secrets_when_decoding_then_same_key_bytes(self):
        # Given
        spellings = {'K1': ([K1_STANDARD, K1_LEGACY_URL_SAFE], bytes(range(1, 33))),
                     'K2': ([K2_STANDARD, K2_STANDARD_UNPADDED, K2_LEGACY_URL_SAFE], bytes(range(0xe0, 0x100)))}
        for label, (secrets, expected) in spellings.items():
            with self.subTest(label):
                # When
                keys = {verify_compose.decode_secret(secret) for secret in secrets}

                # Then
                self.assertEqual({expected}, keys)

    def test_given_invalid_secret_when_decoding_then_value_error(self):
        cases = {'mixed alphabets': 'whsec_4OHi4+Tl5ufo6err7O3u7_Dx8vP09fb3-Pn6+/z9/v8',
                 'short key': 'whsec_dGVzdA==',
                 'no prefix': 'AQIDBAUGBwgJCgsMDQ4PEBESExQVFhcYGRobHB0eHyA=',
                 'not base64': 'whsec_!!!not-base64!!!'}
        for label, secret in cases.items():
            with self.subTest(label):
                # When & Then
                with self.assertRaises(ValueError):
                    verify_compose.decode_secret(secret)


class ComposeModelTest(unittest.TestCase):

    # ==================== RENDERING TESTS ====================

    def test_given_nested_compose_when_rendering_yaml_then_round_trips_through_docker_compose_config_semantics(self):
        # Given
        model = verify_compose.build_compose('hookrelay-review:local', 'pw', {'SPRING_PROFILES_ACTIVE': 'local',
                                             'RETENTION_ENABLED': 'true'}, e2e_settings())

        # When
        rendered = verify_compose.yaml_str(model)
        parsed = json.loads(rendered)

        # Then: JSON is YAML 1.2, so Compose reads exactly this structure
        self.assertEqual(json.loads(json.dumps(model, default=str)), parsed)
        receiver = parsed['services']['receiver']
        self.assertEqual({'smoke': {'ipv4_address': '11.111.0.10',
                                    'aliases': ['receiver.smoke.test', 'wrong.smoke.test']}}, receiver['networks'])
        self.assertEqual([{'subnet': '11.111.0.0/24', 'ip_range': '11.111.0.128/25'}],
                         parsed['networks']['smoke']['ipam']['config'])
        self.assertEqual(['smoke'], parsed['services']['backend']['networks'])
        self.assertEqual({'condition': 'service_healthy'}, parsed['services']['backend']['depends_on']['receiver'])
        self.assertIn('-Djavax.net.ssl.trustStore=/run/smoke/truststore.p12',
                      parsed['services']['backend']['environment']['JAVA_TOOL_OPTIONS'])
        self.assertEqual(['/tmp/x/tls/truststore.p12:/run/smoke/truststore.p12:ro'],
                         parsed['services']['backend']['volumes'])
        self.assertTrue(rendered.endswith('\n'))

    def test_given_e2e_compose_when_built_then_receiver_is_non_root_unpublished_and_pinned(self):
        # When
        model = verify_compose.build_compose('img', 'pw', {}, e2e_settings())
        receiver = model['services']['receiver']

        # Then
        self.assertRegex(verify_compose.RECEIVER_IMAGE, r'^python:3\.13\.\d+-alpine@sha256:[0-9a-f]{64}$')
        self.assertEqual(verify_compose.RECEIVER_IMAGE, receiver['image'])
        self.assertNotIn('ports', receiver)
        self.assertNotEqual('0', receiver['user'].split(':')[0])
        self.assertTrue(receiver['read_only'])
        self.assertEqual(['ALL'], receiver['cap_drop'])
        self.assertTrue(all(volume.endswith(':ro') for volume in receiver['volumes'][:3]))
        self.assertNotIn('trustStorePassword', model['services']['backend']['environment']['JAVA_TOOL_OPTIONS'])

    def test_given_plain_compose_when_built_then_no_receiver_network_or_trust_store(self):
        # When
        model = verify_compose.build_compose('img', 'pw', {'A': 'b'})

        # Then
        self.assertEqual({'postgres', 'rabbitmq', 'backend'}, set(model['services']))
        self.assertNotIn('networks', model)
        self.assertNotIn('JAVA_TOOL_OPTIONS', model['services']['backend']['environment'])
        self.assertEqual(['127.0.0.1::8080', '127.0.0.1::9090'], model['services']['backend']['ports'])

    def test_given_any_mode_when_built_then_backend_runs_read_only_without_capabilities(self):
        for label, e2e in (('plain', None), ('e2e', e2e_settings())):
            with self.subTest(label):
                # When
                backend = verify_compose.build_compose('img', 'pw', {}, e2e)['services']['backend']

                # Then: the deployment runtime shape, under which the image HEALTHCHECK must pass
                self.assertTrue(backend['read_only'])
                self.assertEqual(['/tmp:rw,nosuid,nodev,noexec,size=64m'], backend['tmpfs'])
                self.assertEqual(['ALL'], backend['cap_drop'])
                self.assertEqual(['no-new-privileges:true'], backend['security_opt'])

    # ==================== NETWORK TESTS ====================

    def test_given_pool_subnet_when_planning_smoke_network_then_receiver_outside_dynamic_range(self):
        # When
        network, receiver, ip_range = verify_compose.smoke_network('11.111.0.0/24')

        # Then
        self.assertEqual(('11.111.0.0/24', '11.111.0.10', '11.111.0.128/25'), (network, receiver, ip_range))

    def test_given_private_reserved_multicast_or_small_subnet_when_planning_smoke_network_then_refused(self):
        # 224.0.0.0/24 and 239.1.0.0/24 are multicast, which Python reports as is_global and the
        # backend's SSRF policy rejects (CodeRabbit PR #35 M18).
        for subnet in ('10.0.0.0/24', '192.168.10.0/24', '100.64.0.0/24', '198.18.0.0/24',
                       '224.0.0.0/24', '239.1.0.0/24', '240.0.0.0/24',
                       '11.111.0.0/26', '2001:db8::/64', '11.111.0.1/24'):
            with self.subTest(subnet):
                # When & Then
                with self.assertRaises(ValueError):
                    verify_compose.smoke_network(subnet)

    # ==================== SUBNET SELECTION TESTS ====================

    def test_given_no_request_when_choosing_subnet_then_first_free_pool_block_taken(self):
        # Given: an earlier run's network holds 11.111.0.0/24; an unordered shuffle keeps pool order
        existing = {'hookrelay-verify-1a2b3c4d_smoke': [ipaddress.ip_network('11.111.0.0/24')],
                    'bridge': [ipaddress.ip_network('172.17.0.0/16')]}

        # When
        subnet = verify_compose.choose_smoke_subnet(None, existing, rng=NoShuffle())

        # Then
        self.assertEqual('11.111.1.0/24', subnet)
        self.assertEqual('11.111.1.10', verify_compose.smoke_network(subnet)[1])

    def test_given_random_choice_when_choosing_subnet_then_pool_block_that_overlaps_nothing(self):
        # Given
        existing = {'other': [ipaddress.ip_network('11.111.0.0/17')]}

        # When
        subnet = ipaddress.ip_network(verify_compose.choose_smoke_subnet(None, existing))

        # Then
        self.assertTrue(subnet.subnet_of(ipaddress.ip_network(verify_compose.SMOKE_SUBNET_POOL)))
        self.assertFalse(subnet.overlaps(ipaddress.ip_network('11.111.0.0/17')))
        self.assertEqual(24, subnet.prefixlen)

    def test_given_whole_pool_taken_when_choosing_subnet_then_refused_with_hint(self):
        # Given
        existing = {'wide': [ipaddress.ip_network('11.0.0.0/8')]}

        # When & Then
        with self.assertRaisesRegex(ValueError, 'remove stale hookrelay-verify-'):
            verify_compose.choose_smoke_subnet(None, existing, rng=NoShuffle())

    def test_given_requested_subnet_when_choosing_then_kept_or_refused_on_overlap(self):
        existing = {'hookrelay-verify-1a2b3c4d_smoke': [ipaddress.ip_network('11.111.0.0/24')]}
        cases = [('free', '11.112.0.0/24', '11.112.0.0/24'), ('overlapping', '11.111.0.0/23', None),
                 ('multicast', '224.0.0.0/24', None)]
        for label, requested, expected in cases:
            with self.subTest(label):
                if expected is None:
                    # When & Then
                    with self.assertRaises(ValueError):
                        verify_compose.choose_smoke_subnet(requested, existing)
                else:
                    # When
                    subnet = verify_compose.choose_smoke_subnet(requested, existing)

                    # Then
                    self.assertEqual(expected, subnet)

    def test_given_overlap_when_choosing_requested_subnet_then_message_names_the_network(self):
        # Given
        existing = {'hookrelay-verify-1a2b3c4d_smoke': [ipaddress.ip_network('11.111.0.0/24')]}

        # When & Then
        with self.assertRaisesRegex(ValueError, r'overlaps Docker network hookrelay-verify-1a2b3c4d_smoke \(11\.111\.0\.0/24\)'):
            verify_compose.choose_smoke_subnet('11.111.0.0/24', existing)


class FakeClock:
    """A monotonic clock that only sleeping (or a test's probe) advances."""

    def __init__(self):
        self.now = 0.0
        self.sleeps = []

    def __call__(self):
        return self.now

    def sleep(self, seconds):
        self.sleeps.append(seconds)
        self.now += seconds


class NoShuffle:
    """An rng whose shuffle keeps the candidate order, so the first free block is chosen."""

    def shuffle(self, items):
        pass


class RuntimeHelpersTest(unittest.TestCase):

    # ==================== POLLING TESTS ====================

    def test_given_probe_ready_on_third_call_when_polling_then_returns_value_after_two_intervals(self):
        # Given
        clock = FakeClock()
        results = iter([None, [], {'status': 'DELIVERED'}])

        # When
        value = verify_compose.poll_until(lambda remaining: next(results), 10, clock=clock, sleep=clock.sleep)

        # Then
        self.assertEqual({'status': 'DELIVERED'}, value)
        self.assertEqual([0.25, 0.25], clock.sleeps)

    def test_given_probe_never_ready_when_polling_then_stops_at_deadline_without_oversleeping(self):
        # Given
        clock = FakeClock()

        # When
        value = verify_compose.poll_until(lambda remaining: None, 1.1, clock=clock, sleep=clock.sleep)

        # Then
        self.assertIsNone(value)
        self.assertAlmostEqual(1.1, sum(clock.sleeps))
        self.assertLessEqual(max(clock.sleeps), 0.25)

    def test_given_last_sleep_reaches_deadline_when_polling_then_no_further_probe_starts(self):
        # Given: CodeRabbit PR #35 M16; each probe is told the budget it has left
        clock = FakeClock()
        budgets = []

        # When
        value = verify_compose.poll_until(lambda remaining: budgets.append(remaining), 0.5,
                                          clock=clock, sleep=clock.sleep)

        # Then: probes at 0 s and 0.25 s; the sleep to 0.5 s ends the poll without a third probe
        self.assertIsNone(value)
        self.assertEqual([0.5, 0.25], budgets)
        self.assertEqual(0.5, clock.now)

    def test_given_slow_probe_overruns_deadline_when_polling_then_returns_without_sleeping(self):
        # Given
        clock = FakeClock()
        calls = []

        def slow(remaining):
            calls.append(remaining)
            clock.now += 3.0

        # When
        value = verify_compose.poll_until(slow, 2, clock=clock, sleep=clock.sleep)

        # Then
        self.assertIsNone(value)
        self.assertEqual([2], calls)
        self.assertEqual([], clock.sleeps)

    def test_given_zero_timeout_when_polling_then_initial_probe_still_runs(self):
        # Given
        clock = FakeClock()

        # When
        value = verify_compose.poll_until(lambda remaining: {'remaining': remaining}, 0, clock=clock,
                                          sleep=clock.sleep)

        # Then
        self.assertEqual({'remaining': 0.0}, value)

    def test_given_remaining_budget_when_bounding_a_call_then_between_one_and_ten_seconds(self):
        for remaining, expected in ((0.0, 1), (0.4, 1), (3.5, 3.5), (10, 10), (75, 10)):
            with self.subTest(remaining=remaining):
                # When & Then
                self.assertEqual(expected, verify_compose.call_timeout(remaining))

    # ==================== INSTANT TESTS ====================

    def test_given_api_instant_when_parsing_then_aware_utc_datetime(self):
        base = datetime(2026, 12, 3, 10, 0, 0, tzinfo=UTC)
        cases = [('2026-12-03T10:00:00Z', base),
                 ('2026-12-03T10:00:00.5Z', base + timedelta(microseconds=500000)),
                 ('2026-12-03T10:00:00.123456Z', base + timedelta(microseconds=123456)),
                 ('2026-12-03T10:00:00.123456789Z', base + timedelta(microseconds=123456)),
                 ('2026-12-03T11:00:00.000001+01:00', base + timedelta(microseconds=1))]
        for text, expected in cases:
            with self.subTest(text):
                # When
                value = verify_compose.parse_instant(text)

                # Then
                self.assertEqual(expected, value)

    def test_given_malformed_instant_when_parsing_then_value_error(self):
        for text in ('2026-12-03T10:00:00', '2026-12-03T10:00:00.Z', '2026-12-03T10:00:00.1234567890Z', 'soon'):
            with self.subTest(text):
                # When & Then
                with self.assertRaises(ValueError):
                    verify_compose.parse_instant(text)

    # ==================== ARGUMENT TESTS ====================

    def test_given_mode_options_when_parsing_then_newman_and_e2e_imply_fanout_only_e2e_dispatches(self):
        # CodeRabbit PR #35 X7: both collections wait for delivery rows.
        cases = [([], False, False), (['--fanout'], True, False), (['--newman-image', 'hookrelay-newman:ci'], True, False),
                 (['--newman', 'newman'], True, False), (['--e2e'], True, True),
                 (['--e2e', '--newman-image', 'hookrelay-newman:ci'], True, True)]
        for argv, fanout, e2e in cases:
            with self.subTest(argv=argv):
                # When
                args = verify_compose.parse_args(argv)

                # Then
                self.assertEqual((fanout, e2e), (args.fanout, args.e2e))
                self.assertIsNone(args.smoke_subnet)

    # ==================== IMAGE CONTRACT TESTS ====================

    def test_given_released_image_configuration_when_checked_then_no_problems(self):
        for label, expected in (('any revision', None), ('pinned revision', REVISION)):
            with self.subTest(label):
                # When
                problems = verify_compose.image_contract_problems(image_config(), expected)

                # Then
                self.assertEqual([], problems)

    def test_given_image_configuration_defect_when_checked_then_problem_reported(self):
        cases = (
            ('no healthcheck', image_config(Healthcheck=None), None, 'no HEALTHCHECK command'),
            ('healthcheck disabled', image_config(Healthcheck={'Test': ['NONE']}), None, 'no HEALTHCHECK command'),
            ('public port probed', image_config(Healthcheck={'Test': ['CMD', 'bash', '-c', PROBE.replace(
                '127.0.0.1/9090', '127.0.0.1/8080')]}), None, 'does not probe liveness on the management port'),
            ('public port also probed', image_config(Healthcheck={'Test': ['CMD-SHELL', PROBE + ' || curl -f localhost:8080']}),
             None, 'references the public listener port 8080'),
            ('readiness instead of liveness', image_config(Healthcheck={'Test': ['CMD', 'bash', '-c', PROBE.replace(
                'liveness', 'readiness')]}), None, 'does not probe liveness'),
            ('root user', image_config(User=''), None, "user is '', expected '10001:app'"),
            ('no labels', image_config(Labels=None), None, 'org.opencontainers.image.revision is missing or empty'),
            ('empty revision', image_config(Labels={'org.opencontainers.image.revision': ''}), None, 'missing or empty'),
            ('other revision', image_config(), 'f' * 40, f"is '{REVISION}', expected '{'f' * 40}'"),
        )
        for label, config, expected, problem in cases:
            with self.subTest(label):
                # When
                problems = verify_compose.image_contract_problems(config, expected)

                # Then
                self.assertTrue(any(problem in item for item in problems), problems)

    # ==================== REPORT TESTS ====================

    def test_given_failed_assertion_when_checked_then_fail_line_and_remaining_not_verified(self):
        # Given
        out = io.StringIO()
        report = verify_compose.Report(['e2e-delivered', 'e2e-signature', 'e2e-attempt'], out)

        # When
        report.check('e2e-delivered', True, 'DELIVERED')
        with self.assertRaises(verify_compose.SmokeFailure):
            report.check('e2e-signature', False, 'mismatch')
        report.not_verified()

        # Then
        self.assertEqual(['[PASS] e2e-delivered: DELIVERED', '[FAIL] e2e-signature: mismatch',
                          '[NOT VERIFIED] e2e-attempt'], out.getvalue().splitlines())

    def test_given_known_secrets_when_redacting_then_values_replaced(self):
        # When
        text = verify_compose.redact('key hr_live_x and secret whsec_y end', ['hr_live_x', 'whsec_y', ''])

        # Then
        self.assertEqual('key <redacted> and secret <redacted> end', text)

    # ==================== E2E SECRET REDACTION TESTS ====================

    def test_given_subscription_fails_after_endpoint_created_when_running_e2e_then_secret_already_registered(self):
        # Given: CodeRabbit PR #35 M17; the first endpoint is created, its subscription fails
        smoke = ScriptedSmoke({('POST', '/v1/endpoints'): (201, {}, {'id': 'e-1', 'signingSecret': 'whsec_first'}),
                               ('PUT', '/v1/endpoints/e-1/subscriptions/smoke.e2e'): (500, {}, None)})
        sink = ['already-known']

        # When
        with tempfile.TemporaryDirectory() as log_dir, self.assertRaisesRegex(RuntimeError, 'subscription for ok'):
            verify_compose.run_e2e(smoke, verify_compose.Report([], io.StringIO()), 'key-a', 'key-b',
                                   Path(log_dir), sink)

        # Then
        self.assertEqual(['already-known', 'whsec_first'], sink)
        self.assertEqual('backend log: <redacted>', verify_compose.redact('backend log: whsec_first', sink))

    def test_given_receiver_mode_when_building_newman_environment_then_destination_and_flag_set(self):
        # When
        environment = verify_compose.newman_environment('http://backend:8080', 'http://backend:9090',
                                                        'https://receiver.smoke.test', 'a', 'b', 'p', True)

        # Then
        values = {entry['key']: entry['value'] for entry in environment['values']}
        self.assertEqual({'base_url': 'http://backend:8080', 'management_url': 'http://backend:9090',
                          'destination_base_url': 'https://receiver.smoke.test', 'api_key': 'a',
                          'other_api_key': 'b', 'project_id': 'p', 'delivery_receiver': 'true',
                          'environment_kind': 'local'}, values)

    def test_given_environment_kind_when_building_newman_environment_then_kind_set(self):
        # When
        environment = verify_compose.newman_environment('http://backend:8080', 'http://backend:9090',
                                                        'https://8.8.8.8', 'a', 'b', 'p', False, 'beta')

        # Then
        values = {entry['key']: entry['value'] for entry in environment['values']}
        self.assertEqual(('beta', 'false'), (values['environment_kind'], values['delivery_receiver']))

    # ==================== NEWMAN RUN GUARD TESTS ====================

    def test_given_collection_table_when_checked_then_every_collection_exists_and_guard_run_mutates(self):
        # When
        files = {collection: verify_compose.ROOT / 'postman' / f'{collection}.postman_collection.json'
                 for _, collection in verify_compose.NEWMAN_COLLECTIONS}

        # Then
        self.assertIn('HookRelay%20Read-only%20Smoke', files)
        self.assertTrue(all(path.is_file() for path in files.values()), files)
        self.assertIn(verify_compose.GUARD_COLLECTION, files)
        self.assertNotEqual('HookRelay%20Read-only%20Smoke', verify_compose.GUARD_COLLECTION)
        self.assertEqual('beta', verify_compose.GUARD_ENVIRONMENT_KIND)

    def test_given_guard_stopped_the_run_when_checked_then_no_problems(self):
        # Given: Newman's JSON export of a run the guard stopped before its first request
        summary = guard_summary()

        # When
        problems = verify_compose.guard_run_problems(1, summary, '0|0|3', '0|0|3')

        # Then
        self.assertEqual([], problems)

    def test_given_guard_run_defect_when_checked_then_problem_reported(self):
        cases = (
            ('Newman passed', 0, guard_summary(), '1|0|3', 'Newman exited 0'),
            ('request sent', 1, guard_summary(requests=1), '1|0|3', '1 requests sent'),
            ('no export', 1, {}, '1|0|3', 'no request count in the Newman JSON export'),
            ('other failure', 1, guard_summary(message='connect ECONNREFUSED'), '1|0|3', 'no run-guard failure reported'),
            ('row created', 1, guard_summary(), '2|0|3', 'rows changed from 1|0|3 to 2|0|3'),
        )
        for label, returncode, summary, rows_after, problem in cases:
            with self.subTest(label):
                # When
                problems = verify_compose.guard_run_problems(returncode, summary, '1|0|3', rows_after)

                # Then
                self.assertIn(problem, problems)

    def test_given_newman_image_when_building_commands_then_report_directory_mounted_for_its_reporter(self):
        # Given
        args = verify_compose.parse_args(['--e2e', '--newman-image', 'hookrelay-newman:ci'])
        cases = (('json', Path('/tmp/x/newman-guard/newman-guard.json'), '/tmp/x/newman-guard:/reports',
                  '--reporter-json-export'),
                 ('junit', verify_compose.NEWMAN_REPORTS / 'newman-readonly.xml',
                  f'{verify_compose.NEWMAN_REPORTS}:/reports', '--reporter-junit-export'))
        for reporter, report_file, mount, export in cases:
            with self.subTest(reporter):
                # When
                command = verify_compose.newman_command(args, 'hookrelay-verify-1', 'HookRelay%20Read-only%20Smoke',
                                                        Path('/tmp/x/env.json'), ['--reporters', f'cli,{reporter}'],
                                                        report_file)

                # Then
                self.assertIn(mount, command)
                self.assertIn('hookrelay-verify-1_smoke', command)
                self.assertEqual([export, f'/reports/{report_file.name}'], command[-2:])
                self.assertIn('/tmp/x/env.json:/etc/newman/environment.json:ro', command)


def guard_summary(requests=0, message='Refusing to run a mutating collection with environment_kind "beta"'):
    """The parts of Newman's JSON export (run.stats, run.failures) that guard_run_problems reads."""
    return {'run': {'stats': {'requests': {'total': requests, 'failed': 0}},
                    'failures': [{'error': {'message': message}}]}}


class ScriptedSmoke:
    """Answers request(method, path, ...) from a table keyed by method and path."""

    def __init__(self, answers):
        self.answers = answers
        self.calls = []

    def request(self, method, path, key=None, body=None, headers=None, timeout=None):
        self.calls.append((method, path))
        return self.answers[(method, path)]


if __name__ == '__main__':
    unittest.main()
