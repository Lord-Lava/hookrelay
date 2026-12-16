"""Unit tests for scripts/check-brand.py, the repository-wide brand check (brand/README.md), and the
brand matcher of scripts/brand_registry.py.

The product name never appears literally here: the fixtures build it from the registry or from two
halves. Trees are temporary directories with their own scope; the last tests run the check on the
repository itself."""
import importlib.util
import json
import shutil
import sys
import tempfile
import unittest
from pathlib import Path

REPOSITORY = Path(__file__).resolve().parent.parent
sys.path.insert(0, str(REPOSITORY / 'scripts'))
import brand_registry  # noqa: E402

spec = importlib.util.spec_from_file_location('check_brand', REPOSITORY / 'scripts' / 'check-brand.py')
check_brand = importlib.util.module_from_spec(spec)
spec.loader.exec_module(check_brand)

NAME = ''.join(['Hook', 'Relay'])
BRAND = brand_registry.load_brand()
FROZEN = brand_registry.load_frozen()


def scope(roots=('frontend/src/',), generated=(), skip=()):
    return {'$comment': 'test', 'roots': list(roots), 'generated': list(generated),
            'skip': [{'path': path, 'reason': reason} for path, reason in skip]}


class CheckBrandTest(unittest.TestCase):

    def setUp(self):
        self.root = Path(tempfile.mkdtemp(prefix='check-brand-test-'))

    def tearDown(self):
        shutil.rmtree(self.root)

    def write(self, relative, text):
        path = self.root / relative
        path.parent.mkdir(parents=True, exist_ok=True)
        if isinstance(text, bytes):
            path.write_bytes(text)
        else:
            path.write_text(text, encoding='utf-8')

    def scan(self, test_scope):
        return check_brand.scan(self.root, test_scope, BRAND, FROZEN)

    # ==================== ROOT SCAN TESTS ====================

    def test_givenProductNameInDashboardCopy_whenChecked_thenFails(self):
        # Given
        self.write('frontend/src/app/page.tsx', f'export default () => <p>Welcome to {NAME}.</p>;\n')

        # When
        violations, _ = self.scan(scope())

        # Then
        self.assertEqual(1, len(violations))
        self.assertIn('frontend/src/app/page.tsx:1', violations[0])

    def test_givenNameSplitByZeroWidthSpace_whenChecked_thenFails(self):
        # Given
        self.write('frontend/src/lib/copy.ts', "export const text = 'Hook\u200bRelay';\n")

        # When
        violations, _ = self.scan(scope())

        # Then
        self.assertEqual(1, len(violations))

    def test_givenDomainInMarketingRoot_whenChecked_thenFails(self):
        # Given
        self.write('marketing-site/src/pages/index.astro', f'<a href="https://docs.{BRAND["domain"]}/">Docs</a>\n')

        # When
        violations, _ = self.scan(scope(roots=('marketing-site/',)))

        # Then
        self.assertEqual(1, len(violations))
        self.assertIn('marketing-site/src/pages/index.astro:1', violations[0])

    def test_givenFrozenIdentifierInDashboardCopy_whenChecked_thenPasses(self):
        # Given: the current wire spellings, accepted by exact token
        self.write('frontend/src/server/forms.ts', "const PROBLEM = 'urn:hookrelay:problem:';\n"
                   "const REALM_PATH = '/realms/hookrelay';\nconst CLIENT = 'hookrelay-dashboard';\n")

        # When
        violations, _ = self.scan(scope())

        # Then
        self.assertEqual([], violations)

    def test_givenNameNextToFrozenIdentifier_whenChecked_thenStillFails(self):
        # Given
        self.write('frontend/src/server/forms.ts', f"const text = '{NAME} says urn:hookrelay:problem:last-owner';\n")

        # When
        violations, _ = self.scan(scope())

        # Then
        self.assertEqual(1, len(violations))

    def test_givenFrozenTokenWithExtraSuffix_whenChecked_thenFails(self):
        # Given: an allowlisted spelling accepts exactly itself, not a longer brand word built on it
        self.write('frontend/src/lib/x.ts', "const id = 'hookrelay-dashboardsuite hookrelay-mail';\n")

        # When
        violations, _ = self.scan(scope())

        # Then: both words name the brand
        self.assertEqual(2, len(violations))

    def test_givenFrozenTokenExtendedByHyphenOrDot_whenChecked_thenFails(self):
        # Given: an accepted spelling continued into a longer identifier is a new brand identifier
        self.write('frontend/src/lib/x.ts', "const a = 'name: hookrelay-other';\nconst b = 'hookrelay-dashboard.example';\n")

        # When
        violations, _ = self.scan(scope())

        # Then
        self.assertEqual(2, len(violations))

    def test_givenFrozenTokenAtSentenceEnd_whenChecked_thenPasses(self):
        # Given
        self.write('frontend/src/lib/x.ts', '// The client is hookrelay-dashboard.\n')

        # When
        violations, _ = self.scan(scope())

        # Then
        self.assertEqual([], violations)

    def test_givenInternalEnvironmentVariable_whenChecked_thenPasses(self):
        # Given
        self.write('frontend/src/server/config.ts', "const name = 'HOOKRELAY_OIDC_ISSUER';\n")

        # When
        violations, _ = self.scan(scope())

        # Then
        self.assertEqual([], violations)

    def test_givenClassCPathWithReason_whenChecked_thenSkipped(self):
        # Given
        self.write('frontend/src/server/backend/types.gen.ts', f'/** The caller of {NAME}. */\n')

        # When
        violations, _ = self.scan(scope(skip=[('frontend/src/server/backend/types.gen.ts', 'generated from the contract')]))

        # Then
        self.assertEqual([], violations)

    def test_givenGeneratedOutput_whenChecked_thenSkipped(self):
        # Given
        self.write('frontend/src/lib/brand.ts', f"export const brand = {{ productName: '{NAME}' }};\n")

        # When
        violations, _ = self.scan(scope(generated=['frontend/src/lib/brand.ts']))

        # Then
        self.assertEqual([], violations)

    def test_givenBrandOutsideEveryRoot_whenChecked_thenIgnored(self):
        # Given
        self.write('docs/architecture.md', f'# {NAME}\n')

        # When
        violations, _ = self.scan(scope())

        # Then
        self.assertEqual([], violations)

    def test_givenBinaryFile_whenChecked_thenSkippedAndNoted(self):
        # Given
        self.write('frontend/public/favicon.ico', b'\x00\x01\xff\xfe' + NAME.encode())

        # When
        violations, notes = self.scan(scope(roots=('frontend/public/',)))

        # Then
        self.assertEqual([], violations)
        self.assertTrue(any('binary' in note for note in notes))

    def test_givenMissingRoot_whenChecked_thenNotedNotFailed(self):
        # When
        violations, notes = self.scan(scope(roots=('marketing-site/',)))

        # Then
        self.assertEqual([], violations)
        self.assertTrue(any('marketing-site/' in note and 'does not exist' in note for note in notes))

    def test_givenInstalledPackages_whenChecked_thenSkipped(self):
        # Given
        self.write('frontend/src/node_modules/pkg/index.js', f'// {NAME}\n')

        # When
        violations, _ = self.scan(scope())

        # Then
        self.assertEqual([], violations)

    # ==================== SCOPE TESTS ====================

    def test_givenStaleSkippedFile_whenScopeChecked_thenFails(self):
        # When
        violations = check_brand.scope_violations(self.root, scope(skip=[('frontend/src/gone.ts', 'no longer exists')]))

        # Then
        self.assertEqual(1, len(violations))
        self.assertIn('frontend/src/gone.ts', violations[0])

    def test_givenMissingGeneratedOutput_whenScopeChecked_thenFails(self):
        # When
        violations = check_brand.scope_violations(self.root, scope(generated=['frontend/src/lib/brand.ts']))

        # Then
        self.assertEqual(1, len(violations))

    def test_givenSkipOutsideEveryRoot_whenScopeChecked_thenFails(self):
        # Given
        self.write('docs/x.md', 'x\n')

        # When
        violations = check_brand.scope_violations(self.root, scope(skip=[('docs/x.md', 'not a root')]))

        # Then
        self.assertEqual(1, len(violations))

    def test_givenSkipEntryWithoutReason_whenScopeLoaded_thenRejected(self):
        # Given
        path = self.root / 'scope.json'
        path.write_text(json.dumps(scope(skip=[('frontend/src/a.ts', ' ')])))

        # When / Then
        with self.assertRaises(brand_registry.BrandError):
            brand_registry.load_scope(path)

    # ==================== ASSERTED VALUE TESTS ====================

    def write_asserted(self, sender, product, launched, subdomain, refused_subdomain=None):
        self.write('backend/src/main/resources/application.yml',
                   f'      from-name: ${{HOOKRELAY_EMAIL_FROM_NAME:{sender}}}\n      product-name: {product}\n')
        self.write('deploy/compose.email.yml', f'      HOOKRELAY_EMAIL_FROM_NAME: ${{HOOKRELAY_EMAIL_FROM_NAME:-{sender}}}\n')
        self.write('deploy/.env.prod.example', f'HOOKRELAY_EMAIL_FROM_NAME={sender}\n')
        self.write('docs-site/src/launch.ts', f'export const launched = {launched};\n')
        self.write('deploy/bin/deploy.sh',
                   f'\t\t[[ $domain =~ ^{subdomain}\\.$label(\\.$label)+$ && ! $domain =~ ^{refused_subdomain or subdomain}\\.(beta|staging)\\. ]] ||\n'
                   f'\t\t[[ $domain =~ ^{subdomain}\\.$environment\\.$label(\\.$label)+$ ]] ||\n')

    def test_givenAssertedValuesDifferFromRegistry_whenChecked_thenEachIsReported(self):
        # Given
        self.write_asserted('Other', 'Other', 'true', 'mail')

        # When
        violations = check_brand.asserted_value_violations(self.root, BRAND)

        # Then
        self.assertEqual(len(check_brand.ASSERTED), len(violations))
        self.assertTrue(all('the registry says' in violation for violation in violations))

    def test_givenAssertedValuesEqualToRegistry_whenChecked_thenPass(self):
        # Given
        self.write_asserted(BRAND['senders']['fromName'], BRAND['productName'], 'false', BRAND['senders']['subdomain'])

        # When
        violations = check_brand.asserted_value_violations(self.root, BRAND)

        # Then
        self.assertEqual([], violations)

    def test_givenDocsLaunchFlagDiffersFromIndexing_whenChecked_thenFails(self):
        # Given: the docs site is indexed only once brand.indexing.docs says so (DD.6)
        self.write_asserted(BRAND['senders']['fromName'], BRAND['productName'], 'true', BRAND['senders']['subdomain'])

        # When
        violations = check_brand.asserted_value_violations(self.root, BRAND)

        # Then
        self.assertEqual(1, len(violations))
        self.assertIn('docs-site/src/launch.ts', violations[0])

    def test_givenProductionRefusalOnOtherSubdomain_whenChecked_thenFails(self):
        # Given: the production rule refuses notify.beta and notify.staging; on another subdomain that
        # refusal would never match and silently stop refusing
        self.write_asserted(BRAND['senders']['fromName'], BRAND['productName'], 'false', BRAND['senders']['subdomain'],
                            refused_subdomain='mail')

        # When
        violations = check_brand.asserted_value_violations(self.root, BRAND)

        # Then
        self.assertEqual(1, len(violations))
        self.assertIn('deploy/bin/deploy.sh', violations[0])

    def test_givenFrozenIdentifierMissingFromDefinedIn_whenChecked_thenFails(self):
        # Given
        self.write('backend/Example.java', 'class Example {}\n')
        frozen = {'identifiers': [{'id': 'x', 'value': 'hr_test_', 'definedIn': 'backend/Example.java'}]}

        # When
        violations = check_brand.defined_in_violations(self.root, frozen)

        # Then
        self.assertEqual(1, len(violations))

    def test_givenIdentifierOnlyInsideALongerOne_whenDefinedInChecked_thenFails(self):
        # Given: the shorter identifier was renamed, the longer one that starts with it was not
        self.write('backend/Example.java', 'String QUEUE = "acme.events.ingested.v1";\nString NAME = "acme-prod";\n')
        frozen = {'identifiers': [
            {'id': 'exchange', 'value': 'acme.events', 'definedIn': 'backend/Example.java'},
            {'id': 'name', 'value': 'acme', 'definedIn': 'backend/Example.java'},
        ]}

        # When
        violations = check_brand.defined_in_violations(self.root, frozen)

        # Then
        self.assertEqual(2, len(violations))

    def test_givenIdentifierAsWholeToken_whenDefinedInChecked_thenPasses(self):
        # Given
        self.write('backend/Example.java', 'String EXCHANGE = "acme.events";\n')
        frozen = {'identifiers': [{'id': 'exchange', 'value': 'acme.events', 'definedIn': 'backend/Example.java'}]}

        # When
        violations = check_brand.defined_in_violations(self.root, frozen)

        # Then
        self.assertEqual([], violations)

    # ==================== MATCHER TESTS ====================

    def test_givenSharedFixture_whenMatched_thenEveryCaseAgrees(self):
        # Given: the cases docs-site/test/brand.test.ts runs through the TypeScript matcher too
        fixture = brand_registry.read_json(brand_registry.MATCHER_FIXTURE)
        patterns = brand_registry.brand_patterns(fixture['names'])
        for case in fixture['cases']:
            with self.subTest(case['name']):
                # When
                found = [list(finding) for finding in brand_registry.findings(case['text'], patterns)]

                # Then
                self.assertEqual(case['findings'], found)

    def test_givenRegistry_whenNamesDerived_thenContractSpellingIncluded(self):
        # When
        names = brand_registry.brand_names(BRAND)

        # Then
        self.assertIn(BRAND['contractSources']['productName'], names['names'])
        self.assertIn(BRAND['contractSources']['domain'], names['domains'])

    # ==================== REPOSITORY TESTS ====================

    def test_givenRepository_whenChecked_thenNoViolation(self):
        # When
        status = check_brand.main([])

        # Then
        self.assertEqual(0, status)

    def test_givenRepositoryFrozenIdentifiers_whenDefinedInRead_thenEveryValueFound(self):
        # When
        violations = check_brand.defined_in_violations(REPOSITORY, FROZEN)

        # Then
        self.assertEqual([], violations)


if __name__ == '__main__':
    unittest.main()
