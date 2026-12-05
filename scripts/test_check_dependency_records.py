"""Unit tests for scripts/check-dependency-records.py (remediation step R8.7, audit findings L-22, L-26)."""
import importlib.util
import tempfile
import unittest
from pathlib import Path

spec = importlib.util.spec_from_file_location(
    'dependency_records', Path(__file__).with_name('check-dependency-records.py'))
dependency_records = importlib.util.module_from_spec(spec)
spec.loader.exec_module(dependency_records)

CATALOG = '''[versions]
spring-boot = "4.1.2"
google-java-format = "2.0.0"
lombok = "1.18.48"
rabbitmqAmqpClient = "5.34.0"
apacheHttpClient5 = "5.6.5"

[plugins]
spring-boot = { id = "org.springframework.boot", version.ref = "spring-boot" }
'''
REVIEW = ('## Lombok 1.18.48\n## Security override: amqp-client\n## Admission review - httpclient5 5.6.5\n'
          '## Netty decision\n')
STACK = '| Lombok | 1.18.48 |\n| amqp-client | 5.34.0 |\n| httpclient5 | 5.6.5 |\n'


class DependencyRecordsTest(unittest.TestCase):

    def _check(self, catalog=CATALOG, review=REVIEW, stack=STACK):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            for rel, text in {
                dependency_records.CATALOG: catalog,
                dependency_records.REVIEW: review,
                dependency_records.STACK_VERSIONS: stack,
            }.items():
                path = root / rel
                path.parent.mkdir(parents=True, exist_ok=True)
                path.write_text(text, encoding='utf-8')
            return dependency_records.check(root)

    def test_givenCompleteRecords_whenChecked_thenPass(self):
        # Given / When
        problems = self._check()

        # Then
        self.assertEqual([], problems)

    def test_givenCatalogLibraryWithoutReviewRecord_whenChecked_thenFail(self):
        # Given
        review = '## Lombok 1.18.48\n## Admission review - httpclient5 5.6.5\n## Netty decision\n'

        # When
        problems = self._check(review=review)

        # Then
        self.assertEqual(1, len(problems))
        self.assertIn('amqp-client', problems[0])

    def test_givenCatalogLibraryMissingFromStackVersions_whenChecked_thenFail(self):
        # Given
        stack = '| Lombok | 1.18.48 |\n| amqp-client | 5.34.0 |\n'

        # When
        problems = self._check(stack=stack)

        # Then
        self.assertEqual(1, len(problems))
        self.assertIn('httpclient5', problems[0])

    def test_givenUnregisteredCatalogLibrary_whenChecked_thenFail(self):
        # Given
        catalog = CATALOG.replace('[plugins]', 'newLibrary = "1.0.0"\n\n[plugins]')

        # When
        problems = self._check(catalog=catalog)

        # Then
        self.assertEqual(1, len(problems))
        self.assertIn('LIBRARY_TOKENS', problems[0])

    def test_givenNoNettyDecisionRecord_whenChecked_thenFail(self):
        # Given
        review = REVIEW.replace('## Netty decision\n', '')

        # When
        problems = self._check(review=review)

        # Then
        self.assertEqual(1, len(problems))
        self.assertIn('Netty decision', problems[0])

    def test_givenCurrentRepository_whenChecked_thenPass(self):
        # Given
        root = Path(__file__).resolve().parent.parent

        # When
        problems = dependency_records.check(root)

        # Then
        self.assertEqual([], problems)


if __name__ == '__main__':
    unittest.main()
