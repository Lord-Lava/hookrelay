"""Tests of scripts/game-day/gd-values.py: the value store, the endpoint-secret re-keying of
staging-deployment.md section 20 and the SSH pipes to the receiver (P11, item 3). A local TLS fake of
the machine API and a fake ssh stand in for staging; every value is a synthetic sentinel, and every
run asserts that none reached the output."""
import json
import os
import stat
import sys
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent / 'fixtures' / 'game-day'))
import case  # noqa: E402

fakes = case.fakes


class GdValuesStoreTest(case.GameDayCase):

    # ==================== INIT AND PERMISSIONS ====================

    def test_givenNoRunDirectory_whenInit_thenCreatesPrivateDirectories(self):
        # When
        result = self.run_script('gd-values.py', 'init')

        # Then
        self.assertEqual(result.returncode, 0, result.stderr)
        for path in (self.root, self.values):
            self.assertEqual(oct(os.lstat(path).st_mode & 0o777), oct(0o700))

    def test_givenGroupReadableValuesDirectory_whenList_thenRefused(self):
        # Given
        self.init_values()
        os.chmod(self.values, 0o750)

        # When
        result = self.run_script('gd-values.py', 'list')

        # Then
        self.assertEqual(result.returncode, 2)
        self.assertIn('not a private directory', result.stderr)

    def test_givenSymlinkedValuesDirectory_whenList_thenRefused(self):
        # Given
        os.makedirs(self.root, mode=0o700)
        elsewhere = self.tmp / 'elsewhere'
        os.mkdir(elsewhere, 0o700)
        os.symlink(elsewhere, self.values)

        # When
        result = self.run_script('gd-values.py', 'list')

        # Then
        self.assertEqual(result.returncode, 2)
        self.assertIn('not a private directory', result.stderr)

    def test_givenValueReadableByGroup_whenPushed_thenRefusedWithoutValue(self):
        # Given
        self.init_values()
        self.put('key-a', case.api_key(), mode=0o640)
        _, env = fakes.fake_bin(self.tmp / 'fake')

        # When
        result = self.run_script('gd-values.py', 'push-keys', '--tenant', 'a', env=env)

        # Then
        self.assertEqual(result.returncode, 2)
        self.assertIn('value key-a is not a private file', result.stderr)
        self.assertEqual(fakes.calls(env), [])

    # ==================== PUT, LIST AND DELETE ====================

    def test_givenTwoEqualEntries_whenPut_thenWritesPrivateFileAndLogsNameOnly(self):
        # Given
        self.init_values()
        password = self.remember('gd-owner-password', case.token(24))

        # When
        result = self.run_script('gd-values.py', 'put', 'gd-owner-password', input=f'{password}\n{password}\n')

        # Then
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertPrivateFile(self.values / 'gd-owner-password')
        self.assertTrue(self.read(self.values / 'gd-owner-password') == password, 'the file holds the entered value')
        log = self.read(self.root / 'values.log')
        self.assertRegex(log, r'^\d{4}-\d\d-\d\dT\d\d:\d\d:\d\dZ put gd-owner-password\n$')

    def test_givenDifferentEntries_whenPut_thenNothingWritten(self):
        # Given
        self.init_values()
        first, second = self.remember('one', case.token(20)), self.remember('two', case.token(20))

        # When
        result = self.run_script('gd-values.py', 'put', 'gd-owner-password', input=f'{first}\n{second}\n')

        # Then
        self.assertEqual(result.returncode, 1)
        self.assertIn('the two entries differ', result.stderr)
        self.assertFalse((self.values / 'gd-owner-password').exists())

    def test_givenAgentValueName_whenPut_thenRefused(self):
        # Given
        self.init_values()

        # When
        result = self.run_script('gd-values.py', 'put', 'key-a', input='x\nx\n')

        # Then
        self.assertEqual(result.returncode, 2)
        self.assertIn('not a value the maintainer writes', result.stderr)

    def test_givenValues_whenDeleteAll_thenNoneRemainsAndListingByName(self):
        # Given
        self.init_values()
        self.put('key-a', case.api_key())
        self.put('gd-owner-password', case.token(20))
        (self.values / '.hygiene-index').write_text('key-a\t65\tabc\n')

        # When
        result = self.run_script('gd-values.py', 'delete', '--all')

        # Then
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(os.listdir(self.values), [])
        self.assertIn('deleted 3 files', result.stdout)
        self.assertIn('remaining: none', result.stdout)


class GdValuesReceiverTest(case.GameDayCase):

    def setUp(self):
        super().setUp()
        self.init_values()
        self.bin, self.fake_env = fakes.fake_bin(self.tmp / 'fake')
        self.receiver = Path(self.fake_env['FAKE_RECEIVER'])

    # ==================== API KEYS TO THE RECEIVER ====================

    def test_givenTenantKey_whenPushKeys_thenReceiverFilesFromStandardInputOnly(self):
        # Given
        key = self.put('key-a', case.api_key())

        # When
        result = self.run_script('gd-values.py', 'push-keys', '--tenant', 'a', env=self.fake_env)

        # Then
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertTrue(self.read(self.receiver / 'key-a') == key + '\n', 'key-a on the receiver')
        self.assertTrue(self.read(self.receiver / 'hdr-a') == f'X-Api-Key: {key}\n', 'hdr-a on the receiver')
        self.assertEqual(oct(os.lstat(self.receiver / 'key-a').st_mode & 0o777), oct(0o600))
        self.assertIn('key-a on hr-staging-receiver: 65 bytes', result.stdout)
        [call] = fakes.calls(self.fake_env)
        self.assertEqual(call['argv'][-2], 'hr-staging-receiver')
        self.assertFalse(key in ' '.join(call['argv']), 'the key is not an argument')
        self.assertTrue(call['stdin'] == key + '\n', 'the key travels on standard input')
        for option in ('BatchMode=yes', 'StrictHostKeyChecking=yes', 'ForwardAgent=no', 'RequestTTY=no'):
            self.assertIn(option, call['argv'])

    def test_givenMalformedKey_whenPushKeys_thenRefusedBeforeSsh(self):
        # Given
        self.put('key-b', 'hr_live_short')

        # When
        result = self.run_script('gd-values.py', 'push-keys', '--tenant', 'b', env=self.fake_env)

        # Then
        self.assertEqual(result.returncode, 1)
        self.assertIn('key-b is not an API key', result.stderr)
        self.assertEqual(fakes.calls(self.fake_env), [])

    def test_givenWrongHostAnswers_whenPushKeys_thenFailsWithHostGuard(self):
        # Given
        self.put('key-a', case.api_key())

        # When
        result = self.run_script('gd-values.py', 'push-keys', '--tenant', 'a',
                                 env=dict(self.fake_env, FAKE_UNAME_OVERRIDE='hr-beta'))

        # Then
        self.assertEqual(result.returncode, 1)
        self.assertIn('exit 96', result.stderr)
        self.assertFalse((self.receiver / 'key-a').exists())

    def test_givenUnknownTenant_whenPushKeys_thenUsageError(self):
        # When
        result = self.run_script('gd-values.py', 'push-keys', '--tenant', 'a; touch x', env=self.fake_env)

        # Then
        self.assertEqual(result.returncode, 2)
        self.assertEqual(fakes.calls(self.fake_env), [])

    # ==================== CONSOLE COOKIE ====================

    def test_givenOwnerCookie_whenPushCookie_thenCurlConfigOnReceiver(self):
        # Given
        cookie = self.put('cookie-gd-owner', case.token(48, case.ALNUM + '-_.'))

        # When
        result = self.run_script('gd-values.py', 'push-cookie', env=self.fake_env)

        # Then
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertTrue(self.read(self.receiver / 'console.curlrc') == f'cookie = "__Host-hr_session={cookie}"\n',
                        'the curl configuration holds the cookie line')
        self.assertEqual(oct(os.lstat(self.receiver / 'console.curlrc').st_mode & 0o777), oct(0o600))

    def test_givenCookieWithQuote_whenPushCookie_thenRefused(self):
        # Given
        self.put('cookie-gd-owner', 'abc"def' + case.token(20))

        # When
        result = self.run_script('gd-values.py', 'push-cookie', env=self.fake_env)

        # Then
        self.assertEqual(result.returncode, 1)
        self.assertIn('cookie-gd-owner has a character', result.stderr)
        self.assertEqual(fakes.calls(self.fake_env), [])


class GdValuesRotateTest(case.GameDayCase):

    def setUp(self):
        super().setUp()
        self.init_values()
        self.bin, self.fake_env = fakes.fake_bin(self.tmp / 'fake')
        self.receiver = Path(self.fake_env['FAKE_RECEIVER'])
        self.tls = fakes.tls_material(self.tmp)
        self.key_a = self.put('key-a', case.api_key())
        self.ids = {'a1': '0a0a0a0a-0000-4000-8000-000000000001', 'a-dlq': '0a0a0a0a-0000-4000-8000-000000000002'}
        self.new = {name: self.remember(f'secret-{name}', case.signing_secret()) for name in self.ids}
        endpoints = {self.key_a: [{'id': self.ids['a1'], 'url': 'https://receiver.example.invalid/hook/ok?ep=a1'},
                                  {'id': self.ids['a-dlq'], 'url': 'https://receiver.example.invalid/hook/gone?ep=a-dlq'}]}
        self.api = fakes.FakeApi(self.tls['cert'], self.tls['key'], endpoints, {self.ids[n]: s for n, s in self.new.items()})
        self.addCleanup(self.api.close)
        self.trusted = dict(self.fake_env, SSL_CERT_FILE=self.tls['ca'])

    # ==================== ROTATION ====================

    def test_givenTenantA_whenRotate_thenNewSecretsCapturedPushedAndOldDeleted(self):
        # Given
        old = self.put('secret-a1', case.signing_secret())

        # When
        result = self.run_script('gd-values.py', 'rotate-endpoint-secrets', '--api', self.api.url,
                                 '--endpoint', 'a1', '--endpoint', 'a-dlq', env=self.trusted)

        # Then
        self.assertEqual(result.returncode, 0, result.stderr)
        for name in self.ids:
            self.assertPrivateFile(self.values / f'secret-{name}')
            self.assertTrue(self.read(self.values / f'secret-{name}') == self.new[name], f'local secret-{name}')
            self.assertTrue(self.read(self.receiver / f'secret-{name}') == self.new[name], f'receiver secret-{name}')
            self.assertEqual(self.read(self.receiver / f'endpoint-{name}'), self.ids[name])
        self.assertFalse(old in self.read(self.values / 'secret-a1'), 'the superseded secret is gone')
        log = self.read(self.root / 'values.log')
        self.assertRegex(log, r'Z replaced secret-a1\n')
        self.assertRegex(log, r'Z captured secret-a-dlq\n')
        index = self.read(self.values / '.hygiene-index')
        self.assertIn('secret-a1\t', index)
        self.assertIn('secret-a-dlq\t', index)
        for call in fakes.calls(self.fake_env):
            joined = ' '.join(call['argv'])
            for value in (*self.new.values(), self.key_a):
                self.assertFalse(value in joined, 'no value is an SSH argument')
        self.assertEqual([request[:2] for request in self.api.requests][:2],
                         [('GET', '/v1/endpoints?page=0&size=100'), ('POST', f'/v1/endpoints/{self.ids["a1"]}/rotate-secret')])

    def test_givenUntrustedCertificate_whenRotate_thenTlsFailureAndNoRequest(self):
        # When
        result = self.run_script('gd-values.py', 'rotate-endpoint-secrets', '--api', self.api.url, '--endpoint', 'a1',
                                 env=self.fake_env)

        # Then
        self.assertEqual(result.returncode, 1)
        self.assertIn('TLS certificate verification failed', result.stderr)
        self.assertEqual(self.api.requests, [])
        self.assertFalse((self.values / 'secret-a1').exists())

    def test_givenPlainHttpApi_whenRotate_thenRefused(self):
        # When
        result = self.run_script('gd-values.py', 'rotate-endpoint-secrets', '--api', 'http://127.0.0.1:1', '--endpoint', 'a1',
                                 env=self.trusted)

        # Then
        self.assertEqual(result.returncode, 2)
        self.assertIn('--api must be an https:// origin', result.stderr)

    def test_givenOtherHostApi_whenRotate_thenRefusedBeforeAnyRequest(self):
        for api in ('https://api.example.invalid', 'https://user:pw@127.0.0.1:1', 'https://127.0.0.1:1/#x'):
            with self.subTest(api=api):
                # When
                result = self.run_script('gd-values.py', 'rotate-endpoint-secrets', '--api', api, '--endpoint', 'a1',
                                         env=self.trusted)

                # Then
                self.assertEqual(result.returncode, 2)
        self.assertEqual(self.api.requests, [])

    def test_givenRedirectingApi_whenRotate_thenNotFollowed(self):
        # Given
        self.api.statuses['/v1/endpoints?page=0&size=100'] = (302, 'https://elsewhere.invalid/steal')

        # When
        result = self.run_script('gd-values.py', 'rotate-endpoint-secrets', '--api', self.api.url, '--endpoint', 'a1',
                                 env=self.trusted)

        # Then
        self.assertEqual(result.returncode, 1)
        self.assertIn('GET /v1/endpoints answered HTTP 302', result.stderr)
        self.assertEqual(len(self.api.requests), 1)

    def test_givenUnknownEndpointName_whenRotate_thenUsageError(self):
        # When
        result = self.run_script('gd-values.py', 'rotate-endpoint-secrets', '--api', self.api.url, '--endpoint', 'z9',
                                 env=self.trusted)

        # Then
        self.assertEqual(result.returncode, 2)
        self.assertEqual(self.api.requests, [])

    def test_givenRevokedKey_whenRotate_thenStatusOnly(self):
        # Given
        self.put('key-a', case.api_key())

        # When
        result = self.run_script('gd-values.py', 'rotate-endpoint-secrets', '--api', self.api.url, '--endpoint', 'a1',
                                 env=self.trusted)

        # Then
        self.assertEqual(result.returncode, 1)
        self.assertIn('GET /v1/endpoints answered HTTP 401', result.stderr)


if __name__ == '__main__':
    import unittest
    unittest.main()
