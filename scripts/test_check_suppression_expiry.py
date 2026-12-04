"""Unit tests for scripts/check-suppression-expiry.py (remediation step R8.7, audit finding L-12)."""
import datetime
import importlib.util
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


if __name__ == '__main__':
    unittest.main()
