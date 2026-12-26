"""Tests of scripts/game-day/gd-mailbox.py: the read-only reader of the synthetic test mailbox (P11,
item 3, "Mail"). A local IMAP-over-TLS fake with a throw-away CA stands in for the provider; the
addresses, credentials and links are synthetic sentinels, and every run asserts that none of them
reached the output."""
import sys
from datetime import datetime, timedelta, timezone
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent / 'fixtures' / 'game-day'))
import case  # noqa: E402

fakes = case.fakes
NOW = datetime.now(timezone.utc).replace(microsecond=0)


def accept_link(host='app.staging.hook-relay.dev'):
    return f'https://{host}/invitations/accept#token=hri_{case.token(43, case.ALNUM + "_-")}'


class GdMailboxTest(case.GameDayCase):

    def setUp(self):
        super().setUp()
        self.init_values()
        self.tls = fakes.tls_material(self.tmp)
        self.member = self.put('gd-member-address', f'gd-member-{case.token(6).lower()}@mailbox.example.invalid')
        self.owner = self.put('gd-owner-address', f'gd-owner-{case.token(6).lower()}@mailbox.example.invalid')
        self.user = self.put('mailbox-user', f'synthetic-{case.token(8).lower()}@mailbox.example.invalid')
        self.password = self.put('mailbox-password', case.token(24))
        self.trusted = {'SSL_CERT_FILE': self.tls['ca']}

    def serve(self, messages, cert='cert', key='key', trailing_meta=False):
        server = fakes.FakeImap(self.tls[cert], self.tls[key], self.user, self.password, messages, trailing_meta=trailing_meta)
        self.addCleanup(server.close)
        self.put('mailbox-host', f'localhost:{server.port}')
        return server

    def fetch(self, *extra, env=None, since=None):
        since = since or (NOW - timedelta(minutes=5)).strftime('%Y-%m-%dT%H:%M:%SZ')
        return self.run_script('gd-mailbox.py', 'fetch', '--purpose', 'invitation', '--recipient', 'gd-member',
                               '--since', since, '--timeout', '3', '--interval', '0.5', *extra,
                               env=self.trusted if env is None else env)

    # ==================== SELECTION ====================

    def test_givenSeveralMessages_whenFetch_thenNewestMatchingLinkWrittenAndNothingPrinted(self):
        # Given: an older invitation, one to another recipient, one with another subject, the newest one
        older, other, wrong_subject, newest = (self.remember(f'link-{i}', accept_link()) for i in range(4))
        server = self.serve([
            (NOW - timedelta(minutes=3), fakes.invitation_message(self.member, older)),
            (NOW - timedelta(minutes=1), fakes.invitation_message(self.owner, other)),
            (NOW - timedelta(seconds=30), fakes.invitation_message(self.member, wrong_subject, subject='Your account')),
            (NOW - timedelta(minutes=2), fakes.invitation_message(f'Member <{self.member.upper()}>', newest, html=True)),
        ])

        # When
        result = self.fetch()

        # Then
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertPrivateFile(self.values / 'link-invitation')
        self.assertTrue(self.read(self.values / 'link-invitation') == newest, 'the newest matching link was written')
        self.assertRegex(result.stdout, r'2 matching of 4 messages; newest received at \d{4}-\d\d-\d\dT\d\d:\d\d:\d\dZ')
        commands = [command for command, _ in server.commands]
        self.assertIn('EXAMINE', commands)
        self.assertNotIn('SELECT', commands)
        fetches = [argument for command, argument in server.commands if command == 'UID' and 'FETCH' in argument]
        self.assertTrue(fetches and all('BODY.PEEK[' in argument for argument in fetches))

    def test_givenServerSendingUidAfterTheBody_whenFetch_thenLinkWritten(self):
        # Given
        link = self.remember('link-trailing', accept_link())
        self.serve([(NOW, fakes.invitation_message(self.member, link))], trailing_meta=True)

        # When
        result = self.fetch()

        # Then
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertTrue(self.read(self.values / 'link-invitation') == link, 'the link was written')

    def test_givenMessageBeforeSince_whenFetch_thenNotUsedAndBoundedWait(self):
        # Given
        self.serve([(NOW - timedelta(hours=2), fakes.invitation_message(self.member, self.remember('link-old', accept_link())))])

        # When
        result = self.fetch()

        # Then
        self.assertEqual(result.returncode, 3)
        self.assertIn('no matching invitation message within 3 s', result.stderr)
        self.assertFalse((self.values / 'link-invitation').exists())

    def test_givenLinkToAnotherHost_whenFetch_thenIgnored(self):
        # Given
        self.serve([(NOW, fakes.invitation_message(self.member, self.remember('link-x', accept_link('app.evil.invalid'))))])

        # When
        result = self.fetch()

        # Then
        self.assertEqual(result.returncode, 3)
        self.assertIn('1 matching of 1 messages', result.stderr)
        self.assertIn('holds no invitation link', result.stderr)

    def test_givenExistingLink_whenFetch_thenReplaced(self):
        # Given
        self.put('link-invitation', accept_link())
        new = self.remember('link-new', accept_link())
        self.serve([(NOW, fakes.invitation_message(self.member, new))])

        # When
        result = self.fetch()

        # Then
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertTrue(self.read(self.values / 'link-invitation') == new, 'the superseded link was replaced')

    # ==================== TLS AND CREDENTIALS ====================

    def test_givenUntrustedCertificate_whenFetch_thenTlsFailure(self):
        # Given
        self.serve([(NOW, fakes.invitation_message(self.member, self.remember('link-t', accept_link())))])

        # When
        result = self.fetch(env={})

        # Then
        self.assertEqual(result.returncode, 2)
        self.assertIn('TLS certificate verification failed', result.stderr)

    def test_givenCertificateForAnotherName_whenFetch_thenTlsFailure(self):
        # Given
        self.serve([(NOW, fakes.invitation_message(self.member, self.remember('link-w', accept_link())))],
                   cert='wrong_cert', key='wrong_key')

        # When
        result = self.fetch()

        # Then
        self.assertEqual(result.returncode, 2)
        self.assertIn('TLS certificate verification failed', result.stderr)

    def test_givenWrongPassword_whenFetch_thenLoginRefusedWithoutDetail(self):
        # Given
        server = self.serve([])
        server.password = self.remember('other-password', case.token(24))

        # When
        result = self.fetch()

        # Then
        self.assertEqual(result.returncode, 2)
        self.assertIn('the IMAP server refused the login', result.stderr)
        self.assertNotIn('AUTHENTICATIONFAILED', result.stderr)

    def test_givenMissingCredential_whenFetch_thenNamesTheFile(self):
        # Given
        self.serve([])
        (self.values / 'mailbox-password').unlink()

        # When
        result = self.fetch()

        # Then
        self.assertEqual(result.returncode, 2)
        self.assertIn('value mailbox-password is missing', result.stderr)


if __name__ == '__main__':
    import unittest
    unittest.main()
