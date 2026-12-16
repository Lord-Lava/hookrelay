"""Unit tests for scripts/check-dependency-records.py (remediation step R8.7, audit findings L-22, L-26)."""
import importlib.util
import json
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
FRONTEND = {'dependencies': {'next': '16.5.0'}, 'devDependencies': {'@types/node': '26.6.11'}}
FRONTEND_ROWS = ('| Package | Version | Licence |\n|---|---|---|\n| `next` | 16.5.0 | MIT |\n'
                 '| `@types/node` | 26.6.11 | MIT |\n| `astro` | 7.5.1 | MIT |\n| `wrangler` | 4.173.1 | MIT OR Apache-2.0 |\n')
DOCS_SITE = {'dependencies': {'astro': '7.5.1'}, 'devDependencies': {'@types/node': '26.6.11'}}
DOCS_DEPLOY = {'dependencies': {'wrangler': '4.173.1'}}
MARKETING_DEPLOY = {'dependencies': {'wrangler': '4.173.1'}}


class DependencyRecordsTest(unittest.TestCase):

    def _check(self, catalog=CATALOG, review=REVIEW, stack=STACK, frontend=None, docs_site=None, docs_deploy=None, marketing_deploy=None):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            for rel, text in {
                dependency_records.CATALOG: catalog,
                dependency_records.REVIEW: review + FRONTEND_ROWS,
                dependency_records.STACK_VERSIONS: stack,
                dependency_records.FRONTEND_PACKAGE: json.dumps(FRONTEND if frontend is None else frontend),
                dependency_records.DOCS_SITE_PACKAGE: json.dumps(DOCS_SITE if docs_site is None else docs_site),
                dependency_records.DOCS_DEPLOY_PACKAGE: json.dumps(DOCS_DEPLOY if docs_deploy is None else docs_deploy),
                dependency_records.MARKETING_DEPLOY_PACKAGE: json.dumps(MARKETING_DEPLOY if marketing_deploy is None else marketing_deploy),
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

    def test_givenFrontendDependencyWithoutMatchingAdmissionRow_whenChecked_thenFail(self):
        cases = {
            'no row': ({'dependencies': {'next': '16.5.0', 'zod': '4.6.7'}}, 'zod'),
            'row for another version': ({'dependencies': {'next': '16.5.1'}}, 'next'),
            'dev dependency without row': ({'devDependencies': {'typescript': '5.9.3'}}, 'typescript'),
        }
        for case, (frontend, name) in cases.items():
            with self.subTest(case):
                # When
                problems = self._check(frontend=frontend)

                # Then
                self.assertEqual(1, len(problems), problems)
                self.assertIn(f'`{name}`', problems[0])

    def test_givenDocsSiteDependencyWithoutMatchingAdmissionRow_whenChecked_thenFail(self):
        # Given: a documentation-site dependency bumped without its review row (step DD.1)
        problems = self._check(docs_site={'dependencies': {'astro': '7.6.0'}})

        # Then
        self.assertEqual(1, len(problems), problems)
        self.assertIn('`astro` | 7.6.0', problems[0])
        self.assertIn('documentation site', problems[0])

    def test_givenDocsDeployWranglerWithoutMatchingAdmissionRow_whenChecked_thenFail(self):
        # Given: the deploy jobs' Wrangler bumped without its review row (step DD.5)
        problems = self._check(docs_deploy={'dependencies': {'wrangler': '4.174.0'}})

        # Then
        self.assertEqual(1, len(problems), problems)
        self.assertIn('`wrangler` | 4.174.0', problems[0])
        self.assertIn('documentation deploy', problems[0])

    def test_givenMarketingDeployWranglerWithoutMatchingAdmissionRow_whenChecked_thenFail(self):
        # Given: the waitlist Worker's Wrangler bumped without its review row (step MW.4, MW-D32)
        problems = self._check(marketing_deploy={'dependencies': {'wrangler': '4.174.0'}})

        # Then
        self.assertEqual(1, len(problems), problems)
        self.assertIn('`wrangler` | 4.174.0', problems[0])
        self.assertIn('marketing waitlist Worker', problems[0])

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
