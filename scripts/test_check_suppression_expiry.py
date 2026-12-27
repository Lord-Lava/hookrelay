"""Unit tests for scripts/check-suppression-expiry.py (remediation step R8.7, audit finding L-12).

Every date is injected, so no test starts to fail as time passes.
"""
import contextlib
import datetime
import importlib.util
import io
import subprocess
import tempfile
import unittest
from pathlib import Path

spec = importlib.util.spec_from_file_location(
    'suppression_expiry', Path(__file__).with_name('check-suppression-expiry.py'))
suppression_expiry = importlib.util.module_from_spec(spec)
spec.loader.exec_module(suppression_expiry)

TODAY = datetime.date(2026, 12, 4)
XML = ('<suppressions xmlns="https://jeremylong.github.io/DependencyCheck/dependency-suppression.1.3.xsd">'
       '<suppress until="{until}"><sha1>abc</sha1><cve>CVE-2026-0001</cve></suppress></suppressions>')


class SuppressionExpiryTest(unittest.TestCase):

    def test_givenSuppressionExpiringWithin30Days_whenChecked_thenFail(self):
        # Given
        xml = XML.format(until='2026-12-30')

        # When
        problems = suppression_expiry.check(xml, TODAY)

        # Then
        self.assertEqual(1, len(problems))
        self.assertIn('26 days away', problems[0])

    def test_givenSuppressionFarInFuture_whenChecked_thenPass(self):
        # Given
        xml = XML.format(until='2027-02-20')

        # When
        problems = suppression_expiry.check(xml, TODAY)

        # Then
        self.assertEqual([], problems)

    def test_givenMalformedUntil_whenChecked_thenFail(self):
        # Given
        xml = XML.format(until='soon')

        # When
        problems = suppression_expiry.check(xml, TODAY)

        # Then
        self.assertEqual(1, len(problems))
        self.assertIn('malformed', problems[0])

    def test_givenAlreadyExpiredSuppression_whenChecked_thenFail(self):
        # Given
        xml = XML.format(until='2026-11-01')

        # When
        problems = suppression_expiry.check(xml, TODAY)

        # Then
        self.assertEqual(1, len(problems))

    def test_givenSuppressionWithoutUntil_whenChecked_thenFail(self):
        # Given
        xml = XML.replace(' until="{until}"', '')

        # When
        problems = suppression_expiry.check(xml, TODAY)

        # Then
        self.assertIn('no until attribute', problems[0])

    def test_givenOsvExceptionExpiringWithin30Days_whenChecked_thenFail(self):
        # Given
        toml = '[[IgnoredVulns]]\nid = "GHSA-aaaa"\nignoreUntil = 2026-12-20\nreason = "x"\n'

        # When
        problems = suppression_expiry.check_osv(toml, TODAY)

        # Then
        self.assertEqual(1, len(problems))
        self.assertIn('16 days away', problems[0])

    def test_givenOsvExceptionFarInFutureOrMissingExpiry_whenChecked_thenPassOrFail(self):
        # Given
        valid = '[[IgnoredVulns]]\nid = "GHSA-aaaa"\nignoreUntil = 2027-01-31\nreason = "x"\n'
        undated = '[[IgnoredVulns]]\nid = "GHSA-bbbb"\nreason = "x"\n'

        # When / Then
        self.assertEqual([], suppression_expiry.check_osv(valid, TODAY))
        self.assertIn('no ignoreUntil', suppression_expiry.check_osv(undated, TODAY)[0])

    # ==================== TRIVY IGNORE FILES ====================

    @staticmethod
    def trivy(*expiries):
        """An ignore file with one block entry per expiry line (None: no expired_at)."""
        entries = ''.join(
            f'  - id: CVE-2026-{index:04d}\n    purls:\n      - pkg:npm/tar@7.5.22\n'
            '    statement: >-\n      Not reachable.\n      expired_at: 2020-01-01 is prose here.\n'
            + (f'    expired_at: {expiry}\n' if expiry is not None else '')
            for index, expiry in enumerate(expiries, start=1))
        return f'# A header that names - id: CVE-2020-0001\nvulnerabilities:\n{entries}'

    def test_givenTrivyEntryMoreThan7DaysAhead_whenChecked_thenPass(self):
        # Given an entry approved for the shortest usual time, on the last day before the limit
        # When / Then
        self.assertEqual([], suppression_expiry.check_trivy('t.yaml', self.trivy('2026-12-12'), TODAY))

    def test_givenTrivyEntryWithin7DaysOrExpired_whenChecked_thenFailNamingFileAdvisoryAndLine(self):
        for expiry, expected in (('2026-12-11', 'in 7 days'), ('2026-12-05', 'in 1 day'),
                                 ('2026-12-04', 'no longer works since 2026-12-04'),
                                 ('2026-11-30', 'no longer works since 2026-11-30')):
            with self.subTest(expiry=expiry):
                # When
                problems = suppression_expiry.check_trivy('t.yaml', self.trivy('2027-02-01', expiry), TODAY)

                # Then
                self.assertEqual(1, len(problems))
                self.assertIn('t.yaml:', problems[0])
                self.assertIn('CVE-2026-0002', problems[0])
                self.assertIn(expected, problems[0])

    def test_givenTrivyEntryWithMissingOrMalformedExpiry_whenChecked_thenFail(self):
        for expiry, expected in ((None, 'no expired_at'), ('', 'malformed'), ('soon', 'malformed'),
                                 ('2027-02-30', 'malformed'), ('20270201', 'malformed'),
                                 ('"2027-02-01"', 'malformed'), ('2027-02-01T00:00:00Z', 'malformed')):
            with self.subTest(expiry=expiry):
                # When
                problems = suppression_expiry.check_trivy('t.yaml', self.trivy(expiry), TODAY)

                # Then
                self.assertEqual(1, len(problems))
                self.assertIn(expected, problems[0])

    def test_givenTrivyFlowEntries_whenChecked_thenReadLikeBlockEntries(self):
        # Given flow entries, one valid with a trailing comment, one close to its date, one without a date
        text = ('vulnerabilities:\n'
                '  - {id: CVE-2026-0001, purls: *tar, statement: *why, expired_at: 2027-02-01}  # expired_at: x\n'
                "  - {id: CVE-2026-0002, purls: ['pkg:npm/tar@7.5.22'], expired_at: 2026-12-06}\n"
                '  - {id: GHSA-aaaa-bbbb-cccc, purls: *tar, statement: *why}\n')

        # When
        problems = suppression_expiry.check_trivy('t.yaml', text, TODAY)

        # Then
        self.assertEqual(2, len(problems))
        self.assertIn('CVE-2026-0002', problems[0])
        self.assertIn('GHSA-aaaa-bbbb-cccc', problems[1])
        self.assertIn('no expired_at', problems[1])

    def test_givenTrivyFileItCannotRead_whenChecked_thenFailRatherThanSkip(self):
        cases = {
            'an entry whose first key is not id': 'vulnerabilities:\n  - purls: [a]\n    id: CVE-2026-0001\n',
            'a flow entry over two lines': 'vulnerabilities:\n  - {id: CVE-2026-0001,\n     expired_at: 2027-02-01}\n',
            'a flow list': 'vulnerabilities: [{id: CVE-2026-0001, expired_at: 2027-02-01}]\n',
            'a flow list on the next line': 'vulnerabilities:\n  [{id: CVE-2026-0001, expired_at: 2027-02-01}]\n',
            'an alias instead of a list': 'vulnerabilities:\n  *entries\n',
            'the same key twice': 'vulnerabilities:\n  - id: CVE-2026-0001\n    expired_at: 2027-02-01\n'
                                  '    expired_at: 2028-02-01\n',
        }
        for label, text in cases.items():
            with self.subTest(label):
                # When / Then
                self.assertTrue(suppression_expiry.check_trivy('t.yaml', text, TODAY))

    def test_givenTrivyFileWithoutEntries_whenChecked_thenPass(self):
        # Given a file whose exceptions were all removed (the scan scripts still need the file)
        for text in ('# only a comment\n', 'vulnerabilities: []\n', 'vulnerabilities:\n'):
            with self.subTest(text=text):
                # When / Then
                self.assertEqual([], suppression_expiry.check_trivy('t.yaml', text, TODAY))

    def test_givenRepositoryWithSeveralIgnoreFiles_whenListed_thenEveryTrackedOneIsFound(self):
        # Given two tracked ignore files with different names and one that Git ignores
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            (root / 'a' / 'node_modules').mkdir(parents=True)
            for name in ('trivyignore.yaml', 'a/sample-images.trivyignore.yaml', 'a/node_modules/trivyignore.yaml'):
                (root / name).write_text(self.trivy('2027-02-01'))
            (root / '.gitignore').write_text('node_modules/\n')
            subprocess.run(['git', 'init', '-q', directory], check=True)
            subprocess.run(['git', '-C', directory, 'add', '.'], check=True)

            # When
            files = suppression_expiry.trivy_ignore_files(root)

            # Then
            self.assertEqual(['a/sample-images.trivyignore.yaml', 'trivyignore.yaml'],
                             [file.relative_to(root).as_posix() for file in files])

    def test_givenCommittedIgnoreFiles_whenCheckedOnTheirReviewDate_thenEveryEntryIsReadAndPasses(self):
        # Given every ignore file of the repository, on the day of the review of 2026-12-27
        files = suppression_expiry.trivy_ignore_files()

        # Then the known ones are among them and no entry is unreadable, undated or about to end
        names = {file.relative_to(suppression_expiry.REPOSITORY).as_posix() for file in files}
        self.assertLessEqual({'deploy/trivyignore.yaml', 'deploy/postgres/trivyignore.yaml',
                              'deploy/keycloak/trivyignore.yaml', 'docs-site/sample-images.trivyignore.yaml',
                              'postman/newman/trivyignore.yaml'}, names)
        for file in files:
            with self.subTest(file=file.name, directory=file.parent.name):
                text = file.read_text(encoding='utf-8')
                self.assertEqual(text.count('expired_at: 20'), len(suppression_expiry.trivy_entries(text)[0]))
                self.assertEqual([], suppression_expiry.check_trivy(file.name, text, datetime.date(2026, 12, 27)))

    def test_givenADateAfterEveryExpiry_whenRun_thenItFailsNamingTheTrivyFile(self):
        # Given a day after every expiry
        output = io.StringIO()

        # When
        with contextlib.redirect_stdout(output):
            status = suppression_expiry.main(datetime.date(2099, 1, 1))

        # Then
        self.assertEqual(1, status)
        self.assertIn('FAIL deploy/trivyignore.yaml:', output.getvalue())


if __name__ == '__main__':
    unittest.main()
