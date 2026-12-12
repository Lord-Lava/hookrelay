"""Unit tests for scripts/check-docs-site.py (step DD.1 of docs/DEVELOPER_DOCS_PLAN.md, Section 7.5).

Red first: each fixture breaks one rule of the shared npm lock-file policy (scripts/npm_lock_policy.py)
or of the site's own source and licence rules; the repository's docs-site/ passes.
"""
import copy
import datetime
import importlib.util
import json
import tempfile
import unittest
from pathlib import Path

spec = importlib.util.spec_from_file_location('check_docs_site', Path(__file__).with_name('check-docs-site.py'))
check_docs_site = importlib.util.module_from_spec(spec)
spec.loader.exec_module(check_docs_site)

ROOT = Path(__file__).resolve().parent.parent
TODAY = datetime.date(2026, 12, 11)
INTEGRITY = 'sha512-' + 'A' * 86 + '=='


def registry_entry(name, version, licence='MIT', **flags):
    tarball = name.rsplit('/', 1)[-1]
    entry = {'version': version, 'resolved': f'https://registry.npmjs.org/{name}/-/{tarball}-{version}.tgz',
             'integrity': INTEGRITY, 'license': licence}
    entry.update(flags)
    return entry


PACKAGE = {
    'name': 'developer-docs',
    'private': True,
    'engines': {'node': '26.15.0', 'npm': '11.21.3'},
    'dependencies': {'astro': '7.5.1', '@astrojs/starlight': '0.43.3'},
    'devDependencies': {'@axe-core/playwright': '4.14.1'},
}
LOCK = {
    'lockfileVersion': 3,
    'packages': {
        '': {'name': 'developer-docs'},
        'node_modules/astro': registry_entry('astro', '7.5.1'),
        'node_modules/@astrojs/starlight': registry_entry('@astrojs/starlight', '0.43.3'),
        'node_modules/lightningcss': registry_entry('lightningcss', '1.33.0', 'MPL-2.0'),
        'node_modules/lightningcss-linux-x64-musl': registry_entry('lightningcss-linux-x64-musl', '1.33.0', 'MPL-2.0',
                                                                    optional=True),
        'node_modules/@img/sharp-libvips-linux-x64': registry_entry('@img/sharp-libvips-linux-x64', '1.3.5',
                                                                     'LGPL-3.0-or-later', optional=True),
        'node_modules/mdn-data': registry_entry('mdn-data', '2.27.1', 'CC0-1.0'),
        'node_modules/fsevents': registry_entry('fsevents', '2.3.3', optional=True, hasInstallScript=True),
        'node_modules/axe-core': registry_entry('axe-core', '4.14.1', 'MPL-2.0', dev=True),
    },
}
NPMRC = 'registry=https://registry.npmjs.org/\nengine-strict=true\nignore-scripts=true\nsave-exact=true\n'
EXCEPTION = {
    'advisory': 'GHSA-4x64-245j-54h4', 'package': 'css-what', 'version': '6.2.2',
    'reason': 'Build-time only.', 'compensatingControls': 'Our own SVGs only.', 'owner': 'maintainer',
    'reviewBy': '2026-12-20', 'expires': '2027-01-05',
}


class CheckDocsSiteTest(unittest.TestCase):

    def setUp(self):
        self.directory = tempfile.TemporaryDirectory()
        self.root = Path(self.directory.name)
        self.package = copy.deepcopy(PACKAGE)
        self.lock = copy.deepcopy(LOCK)
        self.files = {
            'docs-site/.nvmrc': '26.15.0\n',
            'docs-site/.npmrc': NPMRC,
            'docs-site/audit-exceptions.json': '[]\n',
            'docs-site/src/components/Claim.astro': '<span>{text}</span>\n',
        }

    def tearDown(self):
        self.directory.cleanup()

    def violations(self):
        files = dict(self.files)
        files['docs-site/package.json'] = json.dumps(self.package)
        files['docs-site/package-lock.json'] = json.dumps(self.lock)
        for relative, text in files.items():
            path = self.root / relative
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_text(text, encoding='utf-8')
        return check_docs_site.check(self.root, TODAY)

    def assertViolation(self, rule, fragment):
        violations = self.violations()
        self.assertTrue(any(v.rule == rule and fragment in str(v) for v in violations),
                        f'expected rule {rule} with "{fragment}", got {violations}')

    # ==================== BASELINE TESTS ====================

    def test_givenCompliantFixture_whenChecked_thenNoViolation(self):
        self.assertEqual([], self.violations())

    def test_givenRepositoryDocsSite_whenChecked_thenNoViolation(self):
        # Given: the committed docs-site/ of this repository
        # When
        violations = check_docs_site.check(ROOT)

        # Then
        self.assertEqual([], violations)

    # ==================== SHARED LOCK-FILE POLICY ====================

    def test_givenCaretRange_whenChecked_thenViolation(self):
        self.package['dependencies']['astro'] = '^7.5.1'
        self.assertViolation(1, 'dependencies.astro "^7.5.1"')

    def test_givenNonRegistryResolvedUrl_whenChecked_thenViolation(self):
        self.lock['packages']['node_modules/astro']['resolved'] = 'https://mirror.example/astro-7.5.1.tgz'
        self.assertViolation(3, 'node_modules/astro')

    def test_givenMissingIntegrity_whenChecked_thenViolation(self):
        del self.lock['packages']['node_modules/astro']['integrity']
        self.assertViolation(4, 'no single sha512- integrity')

    def test_givenInstallScriptOutsideAllowlist_whenChecked_thenViolation(self):
        self.lock['packages']['node_modules/astro']['hasInstallScript'] = True
        self.assertViolation(5, 'node_modules/astro')

    def test_givenNvmrcMismatch_whenChecked_thenViolation(self):
        self.files['docs-site/.nvmrc'] = '26.14.0\n'
        self.assertViolation(7, '.nvmrc "26.14.0"')

    def test_givenLegacyPeerDepsOrOverrides_whenChecked_thenViolation(self):
        self.files['docs-site/.npmrc'] = NPMRC + 'legacy-peer-deps=true\n'
        self.package['overrides'] = {'yaml': '2.9.1'}
        self.assertViolation(8, 'sets legacy-peer-deps')
        self.assertViolation(8, 'has an "overrides" key')

    def test_givenExpiredAuditException_whenChecked_thenViolation(self):
        self.files['docs-site/audit-exceptions.json'] = json.dumps([dict(EXCEPTION, reviewBy='2026-11-01',
                                                                         expires='2026-12-01')])
        self.assertViolation(9, 'expired on 2026-12-01')

    def test_givenValidAuditException_whenChecked_thenNoViolation(self):
        self.files['docs-site/audit-exceptions.json'] = json.dumps([EXCEPTION])
        self.assertEqual([], self.violations())

    # ==================== LICENCE ALLOWLIST ====================

    def test_givenUnknownLicence_whenChecked_thenViolation(self):
        self.lock['packages']['node_modules/astro']['license'] = 'SSPL-1.0'
        self.assertViolation(10, 'licence "SSPL-1.0" is not on the reviewed runtime allowlist')

    def test_givenMplOutsideTheBuildTool_whenChecked_thenViolation(self):
        # Given: MPL-2.0 is accepted for lightningcss only, not for another runtime package
        self.lock['packages']['node_modules/astro']['license'] = 'MPL-2.0'
        self.assertViolation(10, 'node_modules/astro')

    def test_givenLgplOnRequiredPackage_whenChecked_thenViolation(self):
        # Given: the sharp binaries pass only as optional packages
        del self.lock['packages']['node_modules/@img/sharp-libvips-linux-x64']['optional']
        self.assertViolation(10, '@img/sharp-libvips-linux-x64')

    # ==================== SOURCE RULES ====================

    def test_givenUnescapedHtmlOrInlineScript_whenChecked_thenViolation(self):
        for line, name in (('<div set:html={x} />', 'set:html'), ('<script is:inline>go()</script>', 'is:inline'),
                           ('node.innerHTML = value;', 'innerHTML')):
            with self.subTest(name):
                self.files['docs-site/src/components/Claim.astro'] = line + '\n'
                self.assertViolation(6, name)


if __name__ == '__main__':
    unittest.main()
