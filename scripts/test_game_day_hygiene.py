"""Tests of scripts/game-day/gd-hygiene.py: the scan of a run log and a transcript export for any
file-captured value (P11, item 3), by SHA-256 digests of the values and their derived forms, so the
checker never holds a value it could print. All values are synthetic sentinels."""
import json
import os
import sys
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent / 'fixtures' / 'game-day'))
import case  # noqa: E402

gdlib = case.gdlib


class GdHygieneTest(case.GameDayCase):

    def setUp(self):
        super().setUp()
        self.init_values()
        self.env.update(GD_ROOT=str(self.root))
        os.environ_backup = dict(os.environ)
        self.addCleanup(self._restore)
        os.environ['GD_ROOT'] = str(self.root)
        os.environ.pop('GD_VALUES', None)

    def _restore(self):
        os.environ.clear()
        os.environ.update(os.environ_backup)

    def capture(self, name, value):
        gdlib.write_value(name, value, replace=True)
        return self.remember(name, value)

    def transcript(self, text, name='transcript.jsonl'):
        path = self.tmp / name
        path.write_text(text)
        return path

    def check(self, *paths):
        return self.run_script('gd-hygiene.py', *map(str, paths))

    # ==================== DETECTION ====================

    def test_givenCleanFiles_whenCheck_thenPassesWithCounts(self):
        # Given
        self.capture('key-a', case.api_key())
        clean = self.transcript('{"role": "assistant", "text": "key-a on hr-staging-receiver: 65 bytes"}\n')

        # When
        result = self.check(clean, self.root / 'values.log')

        # Then
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertRegex(result.stdout, r'clean: 2 files, 1 values')

    def test_givenRawValueInTranscript_whenCheck_thenFailsNamingValueOnly(self):
        # Given
        key = self.capture('key-b', case.api_key())
        leaked = self.transcript(f'{{"text": "X-Api-Key:{key}"}}\n')

        # When
        result = self.check(leaked)

        # Then
        self.assertEqual(result.returncode, 1)
        self.assertIn(f'{leaked}: key-b appears 1 time(s)', result.stdout)

    def test_givenEncodedForms_whenCheck_thenEachDetected(self):
        # Given
        link = self.capture('link-invitation', 'https://app.staging.hook-relay.dev/invitations/accept#token=hri_'
                            + case.token(43, case.ALNUM + '_-'))
        address = self.capture('gd-member-address', f'Gd-Member-{case.token(5)}@Mailbox.example.invalid')
        token_only = link.split('#token=')[1]
        forms = {
            'json-escaped': '{"t": "' + link.replace('/', '\\/') + '"}',
            'unicode-escaped': '{"t": "' + link.replace('&', '\\u0026').replace('#', '\\u0023') + '"}',
            'url-encoded': 'next=' + __import__('urllib.parse').parse.quote(link, safe=''),
            'token alone': f'token {token_only} end',
            'wrapped': f'see {link[:30]}\n{link[30:]} done',
            'lower-case address': f'to {address.lower()}',
        }
        for label, text in forms.items():
            with self.subTest(form=label):
                # When
                result = self.check(self.transcript(text, name=f'{label.replace(" ", "-")}.txt'))

                # Then
                self.assertEqual(result.returncode, 1, label)
                self.assertRegex(result.stdout, r'(link-invitation|gd-member-address) appears')

    def test_givenSupersededValue_whenCheck_thenStillDetected(self):
        # Given
        old = self.capture('secret-a1', case.signing_secret())
        self.capture('secret-a1', case.signing_secret())

        # When
        result = self.check(self.transcript(f'old secret {old}\n'))

        # Then
        self.assertEqual(result.returncode, 1)
        self.assertIn('secret-a1 appears', result.stdout)

    def test_givenBrowserState_whenCheck_thenCookieValueDetected(self):
        # Given
        cookie = case.token(40, case.ALNUM + '-_')
        self.capture('state-gd-owner', json.dumps({'cookies': [{'name': '__Host-hr_session', 'value': cookie}], 'origins': []}))
        self.remember('cookie', cookie)

        # When
        result = self.check(self.transcript(f'Cookie: __Host-hr_session={cookie}\n'))

        # Then
        self.assertEqual(result.returncode, 1)
        self.assertIn('state-gd-owner appears', result.stdout)

    def test_givenDirectory_whenCheck_thenScansItsFiles(self):
        # Given
        key = self.capture('key-c', case.api_key())
        export = self.tmp / 'export'
        export.mkdir()
        (export / 'a.txt').write_text('nothing\n')
        (export / 'b.txt').write_text(key)

        # When
        result = self.check(export)

        # Then
        self.assertEqual(result.returncode, 1)
        self.assertIn('b.txt: key-c appears', result.stdout)

    # ==================== ERRORS ====================

    def test_givenNoIndex_whenCheck_thenRefused(self):
        # When
        result = self.check(self.transcript('x'))

        # Then
        self.assertEqual(result.returncode, 2)
        self.assertIn('no hygiene index', result.stderr)

    def test_givenMissingFile_whenCheck_thenRefused(self):
        # Given
        self.capture('key-a', case.api_key())

        # When
        result = self.check(self.tmp / 'missing.txt')

        # Then
        self.assertEqual(result.returncode, 2)
        self.assertIn('missing.txt: not a readable file or directory', result.stderr)


if __name__ == '__main__':
    import unittest
    unittest.main()
