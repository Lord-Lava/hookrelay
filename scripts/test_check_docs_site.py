"""Unit tests for scripts/check-docs-site.py (step DD.1 of docs/DEVELOPER_DOCS_PLAN.md, Section 7.5).

Red first: each fixture breaks one rule of the shared npm lock-file policy (scripts/npm_lock_policy.py)
or of the site's own source and licence rules; the repository's docs-site/ passes.
"""
import copy
import datetime
import importlib.util
import json
import shutil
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
DEPLOY_PACKAGE = {
    'name': 'developer-docs-deploy',
    'private': True,
    'engines': {'node': '26.15.0', 'npm': '11.21.3'},
    'dependencies': {'wrangler': '4.173.1'},
}
DEPLOY_LOCK = {
    'lockfileVersion': 3,
    'packages': {
        '': {'name': 'developer-docs-deploy'},
        'node_modules/wrangler': registry_entry('wrangler', '4.173.1', 'MIT OR Apache-2.0'),
        'node_modules/esbuild': registry_entry('esbuild', '0.27.3', hasInstallScript=True),
        'node_modules/workerd': registry_entry('workerd', '1.20261201.0', 'Apache-2.0', hasInstallScript=True),
        'node_modules/@img/sharp-libvips-linux-x64': registry_entry('@img/sharp-libvips-linux-x64', '1.3.5',
                                                                     'LGPL-3.0-or-later', optional=True),
        'node_modules/@speed-highlight/core': registry_entry('@speed-highlight/core', '1.2.14', 'CC0-1.0'),
    },
}
EXCEPTION = {
    'advisory': 'GHSA-4x64-245j-54h4', 'package': 'css-what', 'version': '6.2.2',
    'reason': 'Build-time only.', 'compensatingControls': 'Our own SVGs only.', 'owner': 'maintainer',
    'reviewBy': '2026-12-20', 'expires': '2027-01-05',
}


class CheckDocsSiteTest(unittest.TestCase):

    def setUp(self):
        self.directory = tempfile.TemporaryDirectory()
        self.root = Path(self.directory.name)
        self.reset()

    def reset(self):
        self.package = copy.deepcopy(PACKAGE)
        self.lock = copy.deepcopy(LOCK)
        self.deploy_package = copy.deepcopy(DEPLOY_PACKAGE)
        self.deploy_lock = copy.deepcopy(DEPLOY_LOCK)
        self.files = {
            'docs-site/.nvmrc': '26.15.0\n',
            'docs-site/.npmrc': NPMRC,
            'docs-site/audit-exceptions.json': '[]\n',
            'docs-site/src/components/Claim.astro': '<span>{text}</span>\n',
            'docs-site/deploy/.nvmrc': '26.15.0\n',
            'docs-site/deploy/.npmrc': NPMRC,
            'docs-site/deploy/audit-exceptions.json': '[]\n',
        }

    def tearDown(self):
        self.directory.cleanup()

    def violations(self):
        shutil.rmtree(self.root)
        self.root.mkdir()
        files = dict(self.files)
        files['docs-site/package.json'] = json.dumps(self.package)
        files['docs-site/package-lock.json'] = json.dumps(self.lock)
        if self.deploy_package is not None:
            files['docs-site/deploy/package.json'] = json.dumps(self.deploy_package)
            files['docs-site/deploy/package-lock.json'] = json.dumps(self.deploy_lock)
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

    def test_givenReviewedOverrideOnly_whenChecked_thenNoViolation(self):
        self.package['overrides'] = {'svgo@4.1.0': {'css-select': '7.0.0'}}
        self.assertEqual([], self.violations())

    def test_givenChangedOrExtendedReviewedOverride_whenChecked_thenViolation(self):
        for overrides in ({'svgo@4.1.0': {'css-select': '7.0.1'}}, {'svgo': {'css-select': '7.0.0'}},
                          {'svgo@4.1.0': {'css-select': '7.0.0'}, 'yaml': '2.9.1'}, {}):
            with self.subTest(overrides=overrides):
                self.reset()
                self.package['overrides'] = overrides
                self.assertViolation(8, 'has an "overrides" key')

    def test_givenReviewedOverrideInDeployProject_whenChecked_thenViolation(self):
        self.deploy_package['overrides'] = {'svgo@4.1.0': {'css-select': '7.0.0'}}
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

    # ==================== THE DEPLOY PROJECT (docs-site/deploy/, step DD.5) ====================

    def test_givenDeployLockFileBreakingTheSharedPolicy_whenChecked_thenEachViolation(self):
        cases = (
            (3, 'docs-site/deploy/package-lock.json: node_modules/wrangler',
             lambda: self.deploy_lock['packages']['node_modules/wrangler'].update(resolved='https://mirror.example/wrangler.tgz')),
            (4, 'docs-site/deploy/package-lock.json: node_modules/esbuild',
             lambda: self.deploy_lock['packages']['node_modules/esbuild'].pop('integrity')),
            (5, 'docs-site/deploy/package-lock.json: node_modules/@speed-highlight/core',
             lambda: self.deploy_lock['packages']['node_modules/@speed-highlight/core'].update(hasInstallScript=True)),
            (10, 'docs-site/deploy/package-lock.json: node_modules/workerd',
             lambda: self.deploy_lock['packages']['node_modules/workerd'].update(license='SSPL-1.0')),
            (1, 'docs-site/deploy/package.json', lambda: self.deploy_package['dependencies'].update(wrangler='^4.173.1')),
            (7, 'docs-site/deploy/.nvmrc', lambda: self.files.update({'docs-site/deploy/.nvmrc': '26.14.0\n'})),
        )
        for rule, fragment, change in cases:
            with self.subTest(fragment):
                self.reset()
                change()
                self.assertViolation(rule, fragment)

    def test_givenDeployProjectWithMoreThanWranglerOrScriptsRunnable_whenChecked_thenViolation(self):
        cases = (
            ('dependencies other than exactly wrangler', lambda: self.deploy_package['dependencies'].update(lodash='4.17.21')),
            ('dependencies other than exactly wrangler', lambda: self.deploy_package.update(devDependencies={'tsx': '4.21.0'})),
            ('has a "scripts" key', lambda: self.deploy_package.update(scripts={'postinstall': 'node x.js'})),
            ('does not set ignore-scripts=true',
             lambda: self.files.update({'docs-site/deploy/.npmrc': NPMRC.replace('ignore-scripts=true\n', '')})),
            ('does not set registry=https://registry.npmjs.org/',
             lambda: self.files.update({'docs-site/deploy/.npmrc': NPMRC.replace('registry=https://registry.npmjs.org/\n', '')})),
        )
        for fragment, change in cases:
            with self.subTest(fragment):
                self.reset()
                change()
                self.assertViolation(11, fragment)

    def test_givenDeployAuditExceptionMissingOrExpired_whenChecked_thenViolation(self):
        # The deploy jobs' tree has its own audit gate and exceptions (security review M4)
        expired = dict(EXCEPTION, expires='2026-12-01', reviewBy='2026-11-30')
        for text, fragment in (('[' + json.dumps(expired) + ']\n', 'expired on 2026-12-01'), (None, 'file is missing')):
            with self.subTest(fragment):
                self.reset()
                if text is None:
                    del self.files['docs-site/deploy/audit-exceptions.json']
                else:
                    self.files['docs-site/deploy/audit-exceptions.json'] = text
                self.assertViolation(9, fragment)

    def test_givenNoDeployProject_whenChecked_thenViolation(self):
        self.deploy_package = None
        self.assertViolation(2, 'docs-site/deploy/package-lock.json')

    # ==================== SOURCE RULES ====================

    def test_givenUnescapedHtmlOrInlineScript_whenChecked_thenViolation(self):
        for line, name in (('<div set:html={x} />', 'set:html'), ('<script is:inline>go()</script>', 'is:inline'),
                           ('node.innerHTML = value;', 'innerHTML')):
            with self.subTest(name):
                self.files['docs-site/src/components/Claim.astro'] = line + '\n'
                self.assertViolation(6, name)


if __name__ == '__main__':
    unittest.main()
