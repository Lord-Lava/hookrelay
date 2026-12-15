"""Unit tests for deploy/keycloak/bin/render-realm.py (step A.1 of docs/AUTH_PLAN.md).

The renderer runs against temporary environment files and templates; the repository template is
rendered too, so a new token in it fails here before it fails on the host."""
import copy
import importlib.util
import json
import stat
import sys
import tempfile
import unittest
from pathlib import Path

REPOSITORY = Path(__file__).resolve().parent.parent
spec = importlib.util.spec_from_file_location(
    'render_realm', REPOSITORY / 'deploy' / 'keycloak' / 'bin' / 'render-realm.py')
render_realm = importlib.util.module_from_spec(spec)
spec.loader.exec_module(render_realm)
sys.path.insert(0, str(REPOSITORY / 'scripts'))
import brand_registry  # noqa: E402

BRAND = brand_registry.load_brand()

ENVIRONMENT = ('HOOKRELAY_AUTH_HOST=auth.example.com\nHOOKRELAY_DASHBOARD_HOST=app.example.com\n'
               'HOOKRELAY_RUNTIME_DIR={runtime}\n')


class RenderRealmTest(unittest.TestCase):

    def setUp(self):
        self.work = Path(tempfile.mkdtemp(prefix='render-realm-test-'))
        self.env_file = self.work / 'env'
        self.env_file.write_text(ENVIRONMENT.format(runtime=self.work / 'runtime'))

    def tearDown(self):
        for path in sorted(self.work.rglob('*'), reverse=True):
            path.unlink() if path.is_file() else path.rmdir()
        self.work.rmdir()

    # ==================== RENDER TESTS ====================

    def test_givenRepositoryTemplate_whenRendered_thenOriginsReplacedAndFileWorldReadable(self):
        # When
        status = render_realm.main(['--env-file', str(self.env_file)])

        # Then
        self.assertEqual(0, status)
        output = self.work / 'runtime' / 'keycloak-import' / 'hookrelay-realm.json'
        realm = json.loads(output.read_text())
        dashboard = next(client for client in realm['clients'] if client['clientId'] == 'hookrelay-dashboard')
        self.assertEqual(['https://app.example.com/auth/callback'], dashboard['redirectUris'])
        self.assertEqual('https://app.example.com/signed-out', dashboard['attributes']['post.logout.redirect.uris'])
        self.assertNotIn('@', output.read_text().replace('${', ''))
        self.assertEqual(0o644, stat.S_IMODE(output.stat().st_mode))
        self.assertEqual(0o755, stat.S_IMODE(output.parent.stat().st_mode))

    def test_givenAuthOriginToken_whenRendered_thenReplacedByTheAuthHost(self):
        # Given
        template = self.work / 'template.json'
        template.write_text('{"realm": "hookrelay", "attributes": {"x": "@HOOKRELAY_AUTH_ORIGIN@/realms"}}')

        # When
        status = render_realm.main(['--env-file', str(self.env_file), '--template', str(template),
                                    '--output-dir', str(self.work / 'out')])

        # Then
        self.assertEqual(0, status)
        realm = json.loads((self.work / 'out' / 'hookrelay-realm.json').read_text())
        self.assertEqual('https://auth.example.com/realms', realm['attributes']['x'])

    # ==================== BRAND TESTS ====================

    def test_givenRepositoryTemplate_whenRendered_thenDisplayNamesFromTheRegistry(self):
        # When
        status = render_realm.main(['--env-file', str(self.env_file)])

        # Then
        self.assertEqual(0, status)
        realm = json.loads((self.work / 'runtime' / 'keycloak-import' / 'hookrelay-realm.json').read_text())
        self.assertEqual(BRAND['productName'], realm['displayName'])
        names = {client['clientId']: client.get('name') for client in realm['clients']}
        self.assertEqual(f"{BRAND['productName']} dashboard", names['hookrelay-dashboard'])
        self.assertEqual(f"{BRAND['productName']} backend user administration", names['hookrelay-backend-admin'])

    def test_givenBrandFileOption_whenRendered_thenItsProductNameIsUsed(self):
        # Given
        brand = copy.deepcopy(BRAND)
        brand['productName'] = 'Sentinel Brand'
        brand_file = self.work / 'brand.json'
        brand_file.write_text(json.dumps(brand))

        # When
        status = render_realm.main(['--env-file', str(self.env_file), '--brand', str(brand_file),
                                    '--output-dir', str(self.work / 'out')])

        # Then
        self.assertEqual(0, status)
        realm = json.loads((self.work / 'out' / 'hookrelay-realm.json').read_text())
        self.assertEqual('Sentinel Brand', realm['displayName'])

    def test_givenInvalidBrandFile_whenRendered_thenRefusedAndNothingWritten(self):
        # Given: a name that would break out of its JSON string
        brand = copy.deepcopy(BRAND)
        brand['productName'] = 'Bad", "x": "y'
        brand_file = self.work / 'brand.json'
        brand_file.write_text(json.dumps(brand))

        # When
        status = render_realm.main(['--env-file', str(self.env_file), '--brand', str(brand_file),
                                    '--output-dir', str(self.work / 'out')])

        # Then
        self.assertEqual(1, status)
        self.assertFalse((self.work / 'out' / 'hookrelay-realm.json').exists())

    # ==================== REFUSAL TESTS ====================

    def test_givenUnknownToken_whenRendered_thenRefusedAndNothingWritten(self):
        # Given
        template = self.work / 'template.json'
        template.write_text('{"realm": "hookrelay", "smtp": "@KEYCLOAK_SMTP_PASSWORD@"}')

        # When
        status = render_realm.main(['--env-file', str(self.env_file), '--template', str(template),
                                    '--output-dir', str(self.work / 'out')])

        # Then
        self.assertEqual(1, status)
        self.assertFalse((self.work / 'out' / 'hookrelay-realm.json').exists())

    def test_givenInvalidHostNames_whenRendered_thenRefused(self):
        for host in ('', 'Auth.Example.com', 'localhost', 'auth.example.com/x', 'https://auth.example.com'):
            with self.subTest(host=host):
                # Given
                self.env_file.write_text(f'HOOKRELAY_AUTH_HOST={host}\nHOOKRELAY_DASHBOARD_HOST=app.example.com\n'
                                         f'HOOKRELAY_RUNTIME_DIR={self.work / "runtime"}\n')

                # When
                status = render_realm.main(['--env-file', str(self.env_file)])

                # Then
                self.assertEqual(1, status)

    def test_givenRelativeRuntimeDirectory_whenRendered_thenRefused(self):
        # Given
        self.env_file.write_text('HOOKRELAY_AUTH_HOST=auth.example.com\nHOOKRELAY_DASHBOARD_HOST=app.example.com\n'
                                 'HOOKRELAY_RUNTIME_DIR=runtime\n')

        # When
        status = render_realm.main(['--env-file', str(self.env_file)])

        # Then
        self.assertEqual(1, status)

    def test_givenTemplateThatIsNotJsonAfterRendering_whenRendered_thenRefused(self):
        # Given
        template = self.work / 'template.json'
        template.write_text('{"realm": "hookrelay", "x": @HOOKRELAY_AUTH_ORIGIN@}')

        # When
        status = render_realm.main(['--env-file', str(self.env_file), '--template', str(template),
                                    '--output-dir', str(self.work / 'out')])

        # Then
        self.assertEqual(1, status)


if __name__ == '__main__':
    unittest.main()
