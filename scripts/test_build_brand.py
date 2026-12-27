"""Unit tests for scripts/build-brand.py: the registry's generated outputs, the token gates and the
rebrand rehearsal (brand/README.md).

The product name never appears literally here: the fixtures take it from the registry."""
import copy
import importlib.util
import json
import re
import shutil
import sys
import tempfile
import unittest
from pathlib import Path

REPOSITORY = Path(__file__).resolve().parent.parent
sys.path.insert(0, str(REPOSITORY / 'scripts'))
import brand_registry  # noqa: E402

spec = importlib.util.spec_from_file_location('build_brand', REPOSITORY / 'scripts' / 'build-brand.py')
build_brand = importlib.util.module_from_spec(spec)
spec.loader.exec_module(build_brand)

BRAND = brand_registry.load_brand()
FROZEN = brand_registry.load_frozen()
TOKENS = brand_registry.load_tokens()


class BuildBrandTest(unittest.TestCase):

    # ==================== REGISTRY VALIDATION TESTS ====================

    def test_givenRepositoryRegistry_whenLoaded_thenValid(self):
        # When
        brand = brand_registry.load_brand()

        # Then
        self.assertTrue(brand['provisional'])

    def test_givenInvalidRegistryValues_whenValidated_thenEachRefused(self):
        schema = brand_registry.read_json(brand_registry.SCHEMA_FILE)
        cases = {
            'unknown property': lambda brand: brand.update({'colour': 'blue'}),
            'missing name': lambda brand: brand.pop('productName'),
            'quote in the name': lambda brand: brand.update({'productName': 'Bad"Name'}),
            'upper-case domain': lambda brand: brand.update({'domain': 'Example.COM'}),
            'host with a dot': lambda brand: brand['hosts'].update({'api': 'api.x'}),
            'comma in the sender name': lambda brand: brand['senders'].update({'fromName': 'A, B'}),
            'string for a boolean': lambda brand: brand.update({'provisional': 'yes'}),
            'string for an indexing flag': lambda brand: brand['indexing'].update({'marketing': 'no'}),
            'unknown indexing surface': lambda brand: brand['indexing'].update({'dashboard': False}),
            'plain-HTTP marketing origin': lambda brand: brand['marketing'].update({'origin': 'http://site.example'}),
            'marketing origin with a path': lambda brand: brand['marketing'].update({'origin': 'https://site.example/x'}),
            'sender subdomain with a dot': lambda brand: brand['senders'].update({'subdomain': 'notify.x'}),
        }
        for name, change in cases.items():
            with self.subTest(name):
                # Given
                brand = copy.deepcopy(BRAND)
                change(brand)

                # When
                problems = brand_registry.validate(brand, schema)

                # Then
                self.assertTrue(problems, name)

    def test_givenRepositoryRegistry_whenLoaded_thenNothingIndexedBeforeTheNameIsFinal(self):
        # When
        brand = brand_registry.load_brand()

        # Then: MW-D22 and DD.6 flip these, each in its own reviewed change
        self.assertEqual({'docs': False, 'marketing': False}, brand['indexing'])
        self.assertTrue(brand['marketing']['origin'].startswith('https://'))
        self.assertTrue(brand['marketing']['description'])
        self.assertTrue(brand['senders']['subdomain'])

    def test_givenMarketingOriginOnTheProductDomain_whenValidated_thenRefused(self):
        for origin in (f'https://{BRAND["domain"]}', f'https://www.{BRAND["domain"]}', f'https://WWW.{BRAND["domain"]}'):
            with self.subTest(origin):
                # Given: the marketing site is never served on the product's domain (plan SEC-15)
                brand = copy.deepcopy(BRAND)
                brand['marketing']['origin'] = origin

                # When
                problems = brand_registry.registry_problems(brand)

                # Then
                self.assertTrue(problems)

    def test_givenRepositoryMarketingOrigin_whenValidated_thenNoProblem(self):
        # When
        problems = brand_registry.registry_problems(BRAND)

        # Then
        self.assertEqual([], problems)

    def test_givenValueWithTrailingNewline_whenValidated_thenRefused(self):
        schema = brand_registry.read_json(brand_registry.SCHEMA_FILE)
        cases = {
            'product name': lambda brand: brand.update({'productName': brand['productName'] + '\n'}),
            'domain': lambda brand: brand.update({'domain': brand['domain'] + '\n'}),
            'marketing origin': lambda brand: brand['marketing'].update({'origin': brand['marketing']['origin'] + '\n'}),
            'sender subdomain': lambda brand: brand['senders'].update({'subdomain': brand['senders']['subdomain'] + '\n'}),
        }
        for name, change in cases.items():
            with self.subTest(name):
                # Given: Python's $ also matches before a final newline; JSON Schema's (ECMA-262) does not
                brand = copy.deepcopy(BRAND)
                change(brand)

                # When
                problems = brand_registry.validate(brand, schema)

                # Then
                self.assertTrue(problems, name)

    def test_givenRepositorySchema_whenRead_thenEveryPatternAnchored(self):
        # Given: validate() matches a pattern against the whole value
        schema_text = brand_registry.SCHEMA_FILE.read_text(encoding='utf-8')

        # When
        patterns = [match for match in re.findall(r'"pattern": ("(?:[^"\\]|\\.)*")', schema_text)]

        # Then
        self.assertTrue(patterns)
        for pattern in (json.loads(text) for text in patterns):
            self.assertTrue(pattern.startswith('^') and pattern.endswith('$'), pattern)

    def test_givenUnsupportedSchemaKeyword_whenValidated_thenRefused(self):
        # When / Then
        with self.assertRaises(brand_registry.BrandError):
            brand_registry.validate('x', {'type': 'string', 'format': 'email'})

    # ==================== OUTPUT TESTS ====================

    def test_givenSameRegistry_whenBuiltTwice_thenIdenticalOutput(self):
        # When
        first = build_brand.outputs(BRAND, FROZEN, TOKENS)
        second = build_brand.outputs(copy.deepcopy(BRAND), copy.deepcopy(FROZEN), copy.deepcopy(TOKENS))

        # Then
        self.assertEqual(first, second)
        self.assertEqual(sorted(brand_registry.load_scope()['generated']), sorted(first))

    def test_givenCommittedOutputs_whenChecked_thenCurrent(self):
        # When
        stale = build_brand.stale_outputs(REPOSITORY, build_brand.outputs(BRAND, FROZEN, TOKENS))

        # Then
        self.assertEqual([], stale, 'run python3 scripts/build-brand.py')

    def test_givenEditedOutput_whenChecked_thenReportedStale(self):
        # Given
        built = build_brand.outputs(BRAND, FROZEN, TOKENS)
        edited = dict(built)
        edited['frontend/src/lib/brand.ts'] = built['frontend/src/lib/brand.ts'] + '// edited\n'

        # When
        stale = build_brand.stale_outputs(REPOSITORY, edited)

        # Then
        self.assertEqual(['frontend/src/lib/brand.ts'], stale)

    def test_givenDocsBrandModule_whenGenerated_thenExportShapeUnchanged(self):
        # When
        module = build_brand.outputs(BRAND, FROZEN, TOKENS)['docs-site/src/brand.ts']

        # Then: the exports docs-site imports, and the spellings scripts/rebrand-test.ts rewrites
        exports = re.findall(r'^export (?:const|function) (\w+)', module, re.MULTILINE)
        self.assertEqual(['brand', 'origins', 'repositoryLinks', 'contacts', 'wireContract', 'applyBrandTokens', 'applyBrand'],
                         exports)
        self.assertIn(f"const domain = '{BRAND['domain']}';", module)
        self.assertIn(f"repository: '{BRAND['github']['repository']}'", module)
        self.assertLess(module.index('contractSources:'), module.index('export const origins'))

    def test_givenMarketingBrandModule_whenGenerated_thenExportShapeAndValuesFromRegistry(self):
        # When
        module = build_brand.outputs(BRAND, FROZEN, TOKENS)['marketing-site/src/config/brand.ts']

        # Then: the exports src/config/site.ts re-exports, and the spellings the site's rebrand test rewrites
        self.assertEqual(['brand', 'indexing', 'siteOrigin'],
                         re.findall(r'^export (?:const|function) (\w+)', module, re.MULTILINE))
        self.assertIn(f"  productName: '{BRAND['productName']}',", module)
        self.assertIn(f"  wordmark: '{BRAND['wordmark']['text']}',", module)
        self.assertIn(f"  domain: '{BRAND['domain']}',", module)
        self.assertIn(f"    owner: '{BRAND['github']['owner']}',", module)
        self.assertIn(f"    repository: '{BRAND['github']['repository']}',", module)
        self.assertIn(f"export const siteOrigin = '{BRAND['marketing']['origin']}';", module)

    def test_givenMarketingFlags_whenGenerated_thenTypeScriptBooleansFollowTheRegistry(self):
        for flag in (True, False):
            with self.subTest(flag):
                # Given
                brand = copy.deepcopy(BRAND)
                brand['provisional'] = brand['indexing']['marketing'] = flag

                # When
                module = build_brand.marketing_brand_module(brand)

                # Then
                self.assertIn(f'  provisional: {str(flag).lower()},', module)
                self.assertIn(f'  marketing: {str(flag).lower()},', module)

    def test_givenFrozenIdentifiers_whenDocsModuleGenerated_thenWireContractFromRegistry(self):
        # When
        module = build_brand.outputs(BRAND, FROZEN, TOKENS)['docs-site/src/brand.ts']

        # Then
        for identifier in ('api-key-prefix', 'problem-type-namespace', 'api-key-challenge-realm',
                           'console-challenge-realm', 'signing-secret-prefix'):
            with self.subTest(identifier):
                self.assertIn(brand_registry.frozen_value(FROZEN, identifier), module)

    def test_givenRealmTemplate_whenLocalRealmGenerated_thenTemplateWithLocalValues(self):
        # When
        local = json.loads(build_brand.outputs(BRAND, FROZEN, TOKENS)['config/keycloak/hookrelay-realm.local.json'])

        # Then
        self.assertEqual(BRAND['productName'], local['displayName'])
        self.assertFalse(local['verifyEmail'])
        dashboard = next(client for client in local['clients'] if client['clientId'] == 'hookrelay-dashboard')
        self.assertEqual(['http://localhost:3001/auth/callback'], dashboard['redirectUris'])
        self.assertTrue(dashboard['name'].startswith(BRAND['productName'] + ' '))

    def test_givenProductNameWithSpace_whenBackendModuleBuilt_thenRefused(self):
        # Given: the name is the product token of the webhook and email User-Agents (RFC 9110 section 10.1.5)
        brand = copy.deepcopy(BRAND)
        brand['productName'] = 'Acme Relay'

        # When / Then
        with self.assertRaisesRegex(brand_registry.BrandError, 'RFC 9110 token'):
            build_brand.brand_java(brand)

    def test_givenProductNameWithTrailingNewline_whenBackendModuleBuilt_thenRefused(self):
        # Given
        brand = copy.deepcopy(BRAND)
        brand['productName'] = 'AcmeRelay\n'

        # When / Then
        with self.assertRaisesRegex(brand_registry.BrandError, 'RFC 9110 token'):
            build_brand.brand_java(brand)

    def test_givenHyphenatedProductName_whenBackendModuleBuilt_thenAccepted(self):
        # Given
        brand = copy.deepcopy(BRAND)
        brand['productName'] = 'Acme-Relay'

        # When
        java = build_brand.brand_java(brand)

        # Then
        self.assertIn('PRODUCT_NAME = "Acme-Relay";', java)

    def test_givenBrandJava_whenGenerated_thenProductNameConstant(self):
        # When
        java = build_brand.outputs(BRAND, FROZEN, TOKENS)['backend/src/main/java/com/hookrelay/common/Brand.java']

        # Then
        self.assertIn(f'public static final String PRODUCT_NAME = "{BRAND["productName"]}";', java)
        self.assertTrue(all(len(line) <= 100 for line in java.splitlines()))

    # ==================== TOKEN GATE TESTS ====================

    def test_givenRepositoryTokens_whenGated_thenEveryPairPassesInBothThemes(self):
        # When
        problems = build_brand.token_problems(TOKENS)

        # Then
        self.assertEqual([], problems)

    def test_givenContrastPairBelowRequirement_whenTokensBuilt_thenFails(self):
        # Given
        tokens = copy.deepcopy(TOKENS)
        tokens['pairs'].append({'foreground': 'color.text.tertiary', 'background': 'color.surface.page', 'minimum': 21,
                                'use': 'impossible'})

        # When
        problems = build_brand.token_problems(tokens)

        # Then
        self.assertEqual(2, len(problems))
        self.assertTrue(all('impossible' in problem for problem in problems))

    def test_givenUnresolvedAlias_whenTokensBuilt_thenFails(self):
        # Given
        tokens = copy.deepcopy(TOKENS)
        tokens['dark'][('color', 'text', 'primary')]['$value'] = '{color.neutral.12}'

        # When
        problems = build_brand.token_problems(tokens)

        # Then
        self.assertTrue(any('color.neutral.12' in problem for problem in problems))

    def test_givenRoleMissingInOneTheme_whenTokensBuilt_thenFails(self):
        # Given
        tokens = copy.deepcopy(TOKENS)
        del tokens['light'][('color', 'grid')]

        # When
        problems = build_brand.token_problems(tokens)

        # Then
        self.assertTrue(any('color.grid' in problem for problem in problems))

    def test_givenRepositoryThemes_whenLoaded_thenEveryDashboardStatusSetComplete(self):
        # Given: the dashboard's status sets (text, background, border, banner background), which the
        # dashboard token step (MW-Q24) takes from the registry
        expected = {('color', 'status', status + suffix)
                    for status in ('success', 'warning', 'danger', 'info', 'neutral')
                    for suffix in ('', '-bg', '-border', '-banner-bg')}

        for theme in ('dark', 'light'):
            # When
            defined = {path for path in TOKENS[theme] if path[:2] == ('color', 'status')}

            # Then
            self.assertEqual(set(), expected - defined, theme)

    def test_givenStatusSets_whenGated_thenEveryTextPairDeclared(self):
        # Given
        declared = {(pair['foreground'], pair['background']) for pair in TOKENS['pairs']}

        # When
        missing = [(f'color.status.{status}', f'color.status.{status}{suffix}')
                   for status in ('success', 'warning', 'danger', 'info', 'neutral')
                   for suffix in ('-bg', '-banner-bg')
                   if (f'color.status.{status}', f'color.status.{status}{suffix}') not in declared]

        # Then
        self.assertEqual([], missing)

    def test_givenRepositoryThemes_whenLoaded_thenEveryDashboardOnlyRoleDefinedInBoth(self):
        # Given: the dashboard roles that had no registry counterpart before its token step (MW-Q24)
        expected = {('color', 'text', 'error'), ('color', 'text', 'on-danger'), ('color', 'border', 'invalid'),
                    ('color', 'danger', 'fill'), ('color', 'danger', 'fill-hover'),
                    ('color', 'disabled', 'bg'), ('color', 'disabled', 'text'), ('color', 'disabled', 'border'),
                    ('color', 'nav', 'current-bg'), ('color', 'nav', 'current-text'), ('color', 'nav', 'current-bar'),
                    ('color', 'tooltip', 'bg'), ('color', 'tooltip', 'text'), ('color', 'status', 'banner-link')}

        for theme in ('dark', 'light'):
            # Then
            self.assertEqual(set(), expected - set(TOKENS[theme]), theme)

    def test_givenDarkOverlay_whenResolved_thenRaisedAboveThePageAndDistinctFromTheHoverFill(self):
        # Given: dialogs and popovers hold hovered items (the dashboard's switcher and menus)
        def hex_of(*path):
            return brand_registry.resolve(path, TOKENS['primitives'], TOKENS['dark'])

        # When
        overlay = hex_of('color', 'surface', 'overlay')

        # Then
        self.assertGreater(brand_registry.luminance(overlay), brand_registry.luminance(hex_of('color', 'surface', 'page')))
        self.assertNotEqual(hex_of('color', 'surface', 'hover'), overlay)

    def test_givenRepositoryLegacyAliases_whenGated_thenEveryAliasNamesARoleOfBothThemes(self):
        # Given
        aliases = TOKENS['aliases']

        # Then: the dashboard's names that differ from the registry's (MW-D19 keeps them)
        self.assertEqual('color.surface.page', aliases['color-page'])
        self.assertEqual('color.status.success', aliases['status-success-text'])
        self.assertGreaterEqual(len(aliases), 30)
        for target in aliases.values():
            self.assertIn(tuple(target.split('.')), TOKENS['dark'], target)

    def test_givenLegacyAliasToAnUnknownRole_whenTokensBuilt_thenFails(self):
        # Given
        tokens = copy.deepcopy(TOKENS)
        tokens['aliases']['color-page'] = 'color.surface.paper'

        # When
        problems = build_brand.token_problems(tokens)

        # Then
        self.assertEqual(1, len(problems))
        self.assertIn('color.surface.paper', problems[0])

    def test_givenLegacyAliasThatShadowsARegistryProperty_whenTokensBuilt_thenFails(self):
        # Given: an alias named like a registry custom property would point the property at itself
        tokens = copy.deepcopy(TOKENS)
        tokens['aliases']['color-surface-page'] = 'color.surface.page'

        # When
        problems = build_brand.token_problems(tokens)

        # Then
        self.assertEqual(1, len(problems))
        self.assertIn('--hr-color-surface-page', problems[0])

    def test_givenContrastRecord_whenGenerated_thenEveryPairWithBothThemesAndItsMinimum(self):
        # When
        record = build_brand.outputs(BRAND, FROZEN, TOKENS)['brand/generated/contrast.md']

        # Then: one table row per pair, each ratio at or above its minimum
        rows = re.findall(r'^\| (\d+) \| `([a-z0-9.-]+)` \| `([a-z0-9.-]+)` \| ([\d.]+):1 \| ([\d.]+):1 \| ([\d.]+):1 \| ', record, re.M)
        self.assertEqual(len(TOKENS['pairs']), len(rows))
        for number, foreground, background, dark, light, minimum in rows:
            self.assertGreaterEqual(min(float(dark), float(light)), float(minimum), number)
        self.assertIn('Lowest ratio', record)

    def test_givenBrandStringInTokenFile_whenChecked_thenFails(self):
        # Given
        texts = {'primitives.tokens.json': json.dumps({'font': {'sans': {'$description': f'{BRAND["productName"]} face'}}})}

        # When
        problems = build_brand.token_brand_problems(BRAND, texts)

        # Then
        self.assertEqual(1, len(problems))

    def test_givenRepositoryTokenFiles_whenChecked_thenNoBrandString(self):
        # When
        problems = build_brand.token_brand_problems(BRAND)

        # Then
        self.assertEqual([], problems)

    def test_givenTokensCss_whenGenerated_thenThemeBlocksInMarketingLayout(self):
        # When
        css = build_brand.outputs(BRAND, FROZEN, TOKENS)['brand/generated/tokens.css']

        # Then: the block selectors the marketing site's contrast reader expects
        self.assertRegex(css, r"(?m)^:root \{\n  --hr-neutral-0: #ffffff;")
        self.assertRegex(css, r"(?m)^:root,\n:root\[data-theme='dark'\] \{\n  color-scheme: dark;")
        self.assertRegex(css, r"(?m)^:root\[data-theme='light'\] \{\n  color-scheme: light;")
        self.assertIn('--hr-color-surface-page: var(--hr-neutral-950);', css)
        self.assertIn('--hr-font-sans: "Atkinson Hyperlegible Next",', css)
        self.assertIn('--hr-easing-standard: cubic-bezier(0.2, 0, 0, 1);', css)
        self.assertNotIn('breakpoint', css)

    # ==================== DASHBOARD OUTPUT TESTS ====================

    def test_givenDashboardStylesheet_whenGenerated_thenColoursTypefacesThemesAndAliasesOnly(self):
        # When
        css = build_brand.outputs(BRAND, FROZEN, TOKENS)['frontend/src/styles/tokens.generated.css']

        # Then: the registry's colours and font stacks in the theme blocks of brand/generated/tokens.css
        self.assertRegex(css, r"(?m)^:root \{\n  --hr-neutral-0: #ffffff;")
        self.assertRegex(css, r"(?m)^:root,\n:root\[data-theme='dark'\] \{\n  color-scheme: dark;")
        self.assertRegex(css, r"(?m)^:root\[data-theme='light'\] \{\n  color-scheme: light;")
        self.assertRegex(css, r"(?m)^@media \(prefers-color-scheme: light\) \{\n  :root\[data-theme='system'\] \{")
        self.assertIn('--hr-font-sans: "Atkinson Hyperlegible Next", "Atkinson Fallback",', css)
        self.assertIn('--hr-font-mono: "JetBrains Mono", "JetBrains Mono Fallback",', css)
        self.assertIn('--hr-color-nav-current-bg: var(--hr-cyan-950);', css)
        # the dashboard's names, after the themes, read the roles
        self.assertRegex(css, r"(?ms)^:root \{\n  --hr-color-page: var\(--hr-color-surface-page\);.*\n\}\n\Z")
        self.assertIn('--hr-status-success-text: var(--hr-color-status-success);', css)
        # the dashboard's density stays its own: no space, type scale, radius, weight or motion token
        for absent in ('--hr-space-', '--hr-text-', '--hr-radius-', '--hr-weight-', '--hr-duration-', '--hr-measure'):
            self.assertNotIn(absent, css)

    def test_givenDashboardStylesheet_whenGenerated_thenEveryAliasDeclaredOnce(self):
        # When
        css = build_brand.outputs(BRAND, FROZEN, TOKENS)['frontend/src/styles/tokens.generated.css']

        # Then
        for name, role in TOKENS['aliases'].items():
            expected = f'  --hr-{name}: var(--hr-{role.replace(".", "-")});'
            self.assertEqual(1, css.count(f'--hr-{name}:'), name)
            self.assertIn(expected, css)

    def test_givenDashboardTypefaces_whenGenerated_thenByteCopiesOfTheRegistryFiles(self):
        # When
        built = build_brand.outputs(BRAND, FROZEN, TOKENS)

        # Then: the fonts, their licences and SHA256SUMS, unchanged
        copies = {relative for relative in built if relative.startswith('frontend/src/styles/fonts/')}
        expected = {f'frontend/src/styles/fonts/{name}' for name in [*brand_registry.font_sums(), 'SHA256SUMS']}
        self.assertEqual(expected, copies)
        for relative in copies:
            name = relative.rsplit('/', 1)[1]
            self.assertEqual((brand_registry.FONTS_DIR / name).read_bytes(), built[relative], name)
            self.assertIsInstance(built[relative], bytes)

    def test_givenEditedFontCopy_whenChecked_thenReportedStale(self):
        # Given
        built = build_brand.outputs(BRAND, FROZEN, TOKENS)
        with tempfile.TemporaryDirectory() as scratch:
            root = Path(scratch)
            for relative, content in built.items():
                path = root / relative
                path.parent.mkdir(parents=True, exist_ok=True)
                if isinstance(content, bytes):
                    path.write_bytes(content)
                else:
                    path.write_text(content, encoding='utf-8')
            font = root / 'frontend/src/styles/fonts/atkinson-hyperlegible-next-latin-wght.woff2'
            font.write_bytes(font.read_bytes()[:-1])

            # When
            stale = build_brand.stale_outputs(root, built)

        # Then
        self.assertEqual(['frontend/src/styles/fonts/atkinson-hyperlegible-next-latin-wght.woff2'], stale)

    # ==================== DOCUMENTATION SITE OUTPUT TESTS ====================

    def test_givenDocsStylesheet_whenGenerated_thenStarlightColoursOfBothThemesFromTheRegistry(self):
        # When
        css = build_brand.outputs(BRAND, FROZEN, TOKENS)['docs-site/src/styles/brand-tokens.css']

        # Then: Starlight's own selectors, unlayered (so they override its base layer), resolved values
        self.assertRegex(css, r"(?m)^:root,\n::backdrop \{\n  --sl-color-white: #[0-9a-f]{6};")
        self.assertRegex(css, r"(?m)^:root\[data-theme='light'\],\n\[data-theme='light'\] ::backdrop \{")
        self.assertNotIn('@layer', css)
        dark, light = css.split(":root[data-theme='light']", 1)
        page = {theme: brand_registry.resolve(('color', 'surface', 'page'), TOKENS['primitives'], TOKENS[theme]) for theme in ('dark', 'light')}
        link = {theme: brand_registry.resolve(('color', 'text', 'link'), TOKENS['primitives'], TOKENS[theme]) for theme in ('dark', 'light')}
        self.assertIn(f'--sl-color-black: {page["dark"]};', dark)
        self.assertIn(f'--sl-color-black: {page["light"]};', light)
        self.assertIn(f'--sl-color-accent-high: {link["dark"]};', dark)  # Starlight's link colour on dark
        self.assertIn(f'--sl-color-accent: {link["light"]};', light)  # and on light
        self.assertNotIn('purple', css)  # the tip colour stays Starlight's: the registry has no such hue

    def test_givenDocsColourPairs_whenGated_thenEveryPairPassesInBothThemes(self):
        # When
        problems = build_brand.docs_problems(TOKENS)

        # Then
        self.assertEqual([], problems)
        self.assertGreaterEqual(len(TOKENS['docs']['pairs']), 15)

    def test_givenDocsPairBelowRequirement_whenGated_thenFails(self):
        # Given
        tokens = copy.deepcopy(TOKENS)
        tokens['docs']['pairs'].append({'foreground': '--sl-color-gray-4', 'background': '--sl-color-bg', 'minimum': 4.5,
                                        'use': 'impossible'})

        # When
        problems = build_brand.docs_problems(tokens)

        # Then: gray-4 is decorative in both themes
        self.assertEqual(2, len(problems))
        self.assertTrue(all('impossible' in problem for problem in problems))

    def test_givenDocsVariableMappedToAnUnknownRole_whenGated_thenFails(self):
        # Given
        tokens = copy.deepcopy(TOKENS)
        tokens['docs']['themes']['dark']['--sl-color-white'] = 'color.text.headline'

        # When
        problems = build_brand.docs_problems(tokens)

        # Then
        self.assertTrue(any('color.text.headline' in problem for problem in problems), problems)

    def test_givenDocsVariableDerivedFromAnUnmappedOne_whenGated_thenFails(self):
        # Given: Starlight's derived variables must lead to a mapped scale variable
        tokens = copy.deepcopy(TOKENS)
        tokens['docs']['derived']['light']['--sl-color-bg-nav'] = '--sl-color-gray-9'

        # When
        problems = build_brand.docs_problems(tokens)

        # Then
        self.assertTrue(any('--sl-color-gray-9' in problem for problem in problems), problems)

    def test_givenDocsPairNamingAnUnknownVariable_whenGated_thenFails(self):
        # Given
        tokens = copy.deepcopy(TOKENS)
        tokens['docs']['pairs'].append({'foreground': '--sl-color-white', 'background': '--sl-color-pink-low 12% over --sl-color-bg',
                                        'minimum': 4.5, 'use': 'unknown tint'})

        # When
        problems = build_brand.docs_problems(tokens)

        # Then
        self.assertEqual(2, len(problems))
        self.assertTrue(all('--sl-color-pink-low' in problem for problem in problems))

    def test_givenDocsTintedBackground_whenResolved_thenMixedOverItsBase(self):
        # Given: an aside's background, 12 % of its accent over the page (Starlight's color-mix)
        tokens = copy.deepcopy(TOKENS)
        resolved = build_brand.docs_colours(tokens, 'dark')

        # When
        tint = build_brand.docs_colour('--sl-color-red-high 12% over --sl-color-bg', resolved)

        # Then: between the page and the accent, nearer the page
        page, accent = resolved['--sl-color-bg'], resolved['--sl-color-red-high']
        self.assertGreater(brand_registry.luminance(tint), brand_registry.luminance(page))
        self.assertLess(brand_registry.luminance(tint), brand_registry.luminance(accent))

    # ==================== TYPEFACE TESTS ====================

    def test_givenRegistryTypefaces_whenHashed_thenEveryFileMatchesSha256Sums(self):
        # When
        problems = brand_registry.font_problems()

        # Then
        self.assertEqual([], problems)
        self.assertEqual(['AtkinsonHyperlegibleNext-OFL.txt', 'JetBrainsMono-OFL.txt',
                          'atkinson-hyperlegible-next-latin-wght.woff2', 'jetbrains-mono-latin-wght.woff2'],
                         sorted(brand_registry.font_sums()))

    def test_givenChangedOrUnrecordedTypefaceFile_whenChecked_thenEachReported(self):
        # Given: a copy of the typefaces with one byte of a font changed and an unrecorded file
        with tempfile.TemporaryDirectory() as scratch:
            directory = Path(scratch) / 'fonts'
            shutil.copytree(brand_registry.FONTS_DIR, directory)
            font = directory / 'jetbrains-mono-latin-wght.woff2'
            data = bytearray(font.read_bytes())
            data[-1] ^= 0x01
            font.write_bytes(bytes(data))
            (directory / 'Extra-Italic.woff2').write_bytes(b'unrecorded')

            # When
            problems = brand_registry.font_problems(directory)

        # Then
        self.assertEqual(2, len(problems))
        self.assertTrue(any('jetbrains-mono-latin-wght.woff2' in problem for problem in problems))
        self.assertTrue(any('Extra-Italic.woff2' in problem for problem in problems))

    def test_givenTypefaceLicences_whenRead_thenSilOpenFontLicence11WithoutReservedFontName(self):
        for name in ('AtkinsonHyperlegibleNext-OFL.txt', 'JetBrainsMono-OFL.txt'):
            # When
            licence = (brand_registry.FONTS_DIR / name).read_text(encoding='utf-8')

            # Then
            self.assertIn('SIL Open Font License, Version 1.1', licence, name)
            self.assertNotIn('Reserved Font Name', licence.split('\n')[0], name)

    def test_givenRegistryFontFamilies_whenRead_thenSelfHostedFaceAndItsMetricFallbackFirst(self):
        # When
        sans = TOKENS['primitives'][('font', 'sans')]['$value']
        mono = TOKENS['primitives'][('font', 'mono')]['$value']

        # Then: the faces the subsets are, each followed by its size-adjusted fallback face
        self.assertEqual(['Atkinson Hyperlegible Next', 'Atkinson Fallback'], sans[:2])
        self.assertEqual(['JetBrains Mono', 'JetBrains Mono Fallback'], mono[:2])

    # ==================== REHEARSAL TESTS ====================

    def test_givenSentinelBrand_whenRehearsed_thenNoOldBrandInAnyOutput(self):
        # When
        problems = build_brand.rehearse(BRAND, FROZEN, TOKENS)

        # Then
        self.assertEqual([], problems)

    def test_givenSentinelBrand_whenBuilt_thenSentinelInEveryBrandBearingOutput(self):
        # Given
        sentinel = build_brand.sentinel_brand(BRAND)

        # When
        built = build_brand.outputs(sentinel, FROZEN, TOKENS)

        # Then
        for path in ('docs-site/src/brand.ts', 'frontend/src/lib/brand.ts', 'config/keycloak/hookrelay-realm.local.json',
                     'backend/src/main/java/com/hookrelay/common/Brand.java'):
            with self.subTest(path):
                self.assertIn(build_brand.SENTINEL['productName'], built[path])

    def test_givenFrozenIdentifier_whenRebranded_thenUnchanged(self):
        # Given
        sentinel = build_brand.sentinel_brand(BRAND)

        # When
        docs = build_brand.outputs(sentinel, FROZEN, TOKENS)['docs-site/src/brand.ts']
        realm = json.loads(build_brand.rendered_realm(sentinel))

        # Then
        for identifier in ('api-key-prefix', 'problem-type-namespace', 'api-key-challenge-realm', 'console-challenge-realm'):
            with self.subTest(identifier):
                self.assertIn(brand_registry.frozen_value(FROZEN, identifier), docs)
        self.assertEqual('hookrelay', realm['realm'])
        self.assertIn('hookrelay-dashboard', [client['clientId'] for client in realm['clients']])
        self.assertEqual(build_brand.SENTINEL['productName'], realm['displayName'])

    def test_givenSentinelBrand_whenTokensBuilt_thenTokenOutputsUnchanged(self):
        # When
        current = build_brand.outputs(BRAND, FROZEN, TOKENS)
        rebranded = build_brand.outputs(build_brand.sentinel_brand(BRAND), FROZEN, TOKENS)

        # Then
        for relative in [*build_brand.TOKEN_OUTPUTS, *(path for path in current if path.startswith(build_brand.DASHBOARD_FONTS))]:
            self.assertEqual(current[relative], rebranded[relative], relative)

    def test_givenSentinelBrand_whenSwapped_thenMarketingOriginReplacedAndIndexingKept(self):
        # When
        sentinel = build_brand.sentinel_brand(BRAND)

        # Then
        self.assertEqual(build_brand.SENTINEL['marketingOrigin'], sentinel['marketing']['origin'])
        self.assertEqual(BRAND['indexing'], sentinel['indexing'])
        self.assertEqual([], brand_registry.registry_problems(sentinel))

    def test_givenSentinelBrand_whenMarketingModuleBuilt_thenRepositoryReplaced(self):
        # When
        module = build_brand.marketing_brand_module(build_brand.sentinel_brand(BRAND))

        # Then
        self.assertIn(f"    repository: '{build_brand.SENTINEL['repository']}',", module)
        self.assertNotIn(f"'{BRAND['github']['repository']}'", module)

    def test_givenRegistryFieldTheSentinelMisses_whenRehearsed_thenFails(self):
        # Given: a brand value the sentinel swap does not know about
        brand = copy.deepcopy(BRAND)
        brand['docs']['siteTitle'] = brand['productName'].lower() + ' docs'

        # When
        problems = build_brand.rehearse(brand, FROZEN, TOKENS)

        # Then
        self.assertTrue(problems)


if __name__ == '__main__':
    unittest.main()
