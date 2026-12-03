"""Unit tests for the pure helpers of scripts/verify-compose.py (remediation step R7.3).

The signature tests use the known-answer vectors of docs/receiving-webhooks.md section 8, which
HmacSha256WebhookSignerTest (R1.3) pins for the production signer: the smoke's independent
verifier and the signer must agree on the same inputs. No Docker.
"""
import importlib.util
import io
import json
import unittest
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

    # ==================== NETWORK TESTS ====================

    def test_given_default_subnet_when_planning_smoke_network_then_receiver_outside_dynamic_range(self):
        # When
        network, receiver, ip_range = verify_compose.smoke_network(verify_compose.DEFAULT_SMOKE_SUBNET)

        # Then
        self.assertEqual(('11.111.0.0/24', '11.111.0.10', '11.111.0.128/25'), (network, receiver, ip_range))

    def test_given_private_reserved_or_small_subnet_when_planning_smoke_network_then_refused(self):
        for subnet in ('10.0.0.0/24', '192.168.10.0/24', '100.64.0.0/24', '198.18.0.0/24',
                       '11.111.0.0/26', '2001:db8::/64', '11.111.0.1/24'):
            with self.subTest(subnet):
                # When & Then
                with self.assertRaises(ValueError):
                    verify_compose.smoke_network(subnet)


class RuntimeHelpersTest(unittest.TestCase):

    # ==================== POLLING TESTS ====================

    def test_given_probe_ready_on_third_call_when_polling_then_returns_value_after_two_intervals(self):
        # Given
        clock = [0.0]
        sleeps = []
        results = iter([None, [], {'status': 'DELIVERED'}])

        # When
        value = verify_compose.poll_until(lambda: next(results), 10, clock=lambda: clock[0],
                                          sleep=lambda seconds: (sleeps.append(seconds), clock.__setitem__(0, clock[0] + seconds)))

        # Then
        self.assertEqual({'status': 'DELIVERED'}, value)
        self.assertEqual([0.25, 0.25], sleeps)

    def test_given_probe_never_ready_when_polling_then_stops_at_deadline_without_oversleeping(self):
        # Given
        clock = [0.0]
        sleeps = []

        # When
        value = verify_compose.poll_until(lambda: None, 1.1, clock=lambda: clock[0],
                                          sleep=lambda seconds: (sleeps.append(seconds), clock.__setitem__(0, clock[0] + seconds)))

        # Then
        self.assertIsNone(value)
        self.assertAlmostEqual(1.1, sum(sleeps))
        self.assertLessEqual(max(sleeps), 0.25)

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

    def test_given_receiver_mode_when_building_newman_environment_then_destination_and_flag_set(self):
        # When
        environment = verify_compose.newman_environment('http://backend:8080', 'http://backend:9090',
                                                        'https://receiver.smoke.test', 'a', 'b', 'p', True)

        # Then
        values = {entry['key']: entry['value'] for entry in environment['values']}
        self.assertEqual({'base_url': 'http://backend:8080', 'management_url': 'http://backend:9090',
                          'destination_base_url': 'https://receiver.smoke.test', 'api_key': 'a',
                          'other_api_key': 'b', 'project_id': 'p', 'delivery_receiver': 'true'}, values)


if __name__ == '__main__':
    unittest.main()
