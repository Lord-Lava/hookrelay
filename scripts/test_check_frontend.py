"""Unit tests for scripts/check-frontend.py (step F.1 of docs/FRONTEND_PLAN.md, H.2 and section I)."""
import contextlib
import copy
import datetime
import importlib.util
import io
import json
import shutil
import tempfile
import unittest
from pathlib import Path

spec = importlib.util.spec_from_file_location(
    'check_frontend', Path(__file__).with_name('check-frontend.py'))
check_frontend = importlib.util.module_from_spec(spec)
spec.loader.exec_module(check_frontend)

ROOT = Path(__file__).resolve().parent.parent
TODAY = datetime.date(2026, 12, 7)
INTEGRITY = 'sha512-' + 'A' * 86 + '=='


def registry_entry(name, version, licence='MIT', **flags):
    tarball = name.rsplit('/', 1)[-1]
    entry = {
        'version': version,
        'resolved': f'https://registry.npmjs.org/{name}/-/{tarball}-{version}.tgz',
        'integrity': INTEGRITY,
        'license': licence,
    }
    entry.update(flags)
    return entry


PACKAGE = {
    'name': 'hookrelay-dashboard',
    'private': True,
    'license': 'SEE LICENSE IN ../LICENSE',
    'engines': {'node': '26.13.0', 'npm': '11.20.0'},
    'packageManager': 'npm@11.20.0',
    'dependencies': {'next': '16.5.0', 'react': '19.3.1'},
    'devDependencies': {'typescript': '5.9.3'},
}
LOCK = {
    'name': 'hookrelay-dashboard',
    'lockfileVersion': 3,
    'requires': True,
    'packages': {
        '': {'name': 'hookrelay-dashboard', 'license': 'SEE LICENSE IN ../LICENSE',
             'dependencies': PACKAGE['dependencies'], 'devDependencies': PACKAGE['devDependencies']},
        'node_modules/next': registry_entry('next', '16.5.0'),
        'node_modules/react': registry_entry('react', '19.3.1'),
        'node_modules/caniuse-lite': registry_entry('caniuse-lite', '1.0.30001830', 'CC-BY-4.0'),
        'node_modules/@img/sharp-libvips-linuxmusl-x64': registry_entry(
            '@img/sharp-libvips-linuxmusl-x64', '1.3.5', 'LGPL-3.0-or-later', optional=True),
        'node_modules/@img/sharp-win32-x64': registry_entry(
            '@img/sharp-win32-x64', '0.35.6', 'Apache-2.0 AND LGPL-3.0-or-later', optional=True),
        'node_modules/typescript': registry_entry('typescript', '5.9.3', 'Apache-2.0', dev=True),
        'node_modules/axe-core': registry_entry('axe-core', '4.14.1', 'MPL-2.0', dev=True),
        'node_modules/type-fest': registry_entry('type-fest', '4.41.0', '(MIT OR CC0-1.0)', dev=True),
        'node_modules/playwright': registry_entry('playwright', '1.65.2', 'Apache-2.0', devOptional=True),
    },
}
NPMRC = ('registry=https://registry.npmjs.org/\nengine-strict=true\nignore-scripts=true\n'
         'save-exact=true\nfund=false\naudit-level=high\n')
EXCEPTION = {
    'advisory': 'GHSA-2464-fhr4-w9xw',
    'package': 'next',
    'version': '16.5.0',
    'reason': 'The vulnerable image optimizer is disabled.',
    'compensatingControls': 'images.unoptimized; no optimizer in the standalone output.',
    'owner': 'HookRelay maintainer',
    'reviewBy': '2026-12-21',
    'expires': '2027-01-05',
}
PAGE = 'export default function HomePage() {\n  return <h1>HookRelay</h1>;\n}\n'


class CheckFrontendTest(unittest.TestCase):

    def setUp(self):
        self.directory = tempfile.TemporaryDirectory()
        self.root = Path(self.directory.name)
        self.package = copy.deepcopy(PACKAGE)
        self.lock = copy.deepcopy(LOCK)
        self.files = {
            'frontend/.nvmrc': '26.13.0\n',
            'frontend/.npmrc': NPMRC,
            'frontend/audit-exceptions.json': '[]\n',
            'frontend/src/app/page.tsx': PAGE,
        }

    def tearDown(self):
        self.directory.cleanup()

    def violations(self):
        files = dict(self.files)
        files['frontend/package.json'] = json.dumps(self.package, indent=2)
        files['frontend/package-lock.json'] = json.dumps(self.lock, indent=2)
        for relative, text in files.items():
            path = self.root / relative
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_text(text, encoding='utf-8')
        return check_frontend.check(self.root, TODAY)

    def assertViolation(self, rule, fragment):
        violations = self.violations()
        self.assertTrue(any(v.rule == rule and fragment in str(v) for v in violations),
                        f'expected rule {rule} with "{fragment}", got {violations}')

    # ==================== BASELINE TESTS ====================

    def test_givenCompliantFixture_whenChecked_thenNoViolation(self):
        # Given / When
        violations = self.violations()

        # Then
        self.assertEqual([], violations)

    def test_givenRepositoryFrontend_whenChecked_thenNoViolation(self):
        # Given: the committed frontend/ of this repository

        # When
        violations = check_frontend.check(ROOT)

        # Then
        self.assertEqual([], violations)

    def test_givenRootPackageWithoutResolved_whenChecked_thenNoViolation(self):
        # Given: packages[""] is the project itself, without resolved or integrity
        self.assertNotIn('resolved', self.lock['packages'][''])
        self.assertNotIn('integrity', self.lock['packages'][''])

        # When
        violations = self.violations()

        # Then
        self.assertEqual([], violations)

    # ==================== RULE 1: EXACT VERSIONS ====================

    def test_givenCaretRange_whenChecked_thenViolation(self):
        # Given
        self.package['dependencies']['next'] = '^16.5.0'

        # When / Then
        self.assertViolation(1, 'next')

    def test_givenNonExactSpecifications_whenChecked_thenViolation(self):
        specifications = {
            'tilde range': '~19.3.1',
            'git+https dependency': 'git+https://github.com/facebook/react.git#v19.3.1',
            'tarball dependency': 'https://example.com/react-19.3.1.tgz',
            'npm alias': 'npm:react@19.3.1',
            'dist-tag': 'latest',
            'release candidate': '19.3.1-rc.0',
        }
        for case, specification in specifications.items():
            with self.subTest(case):
                # Given
                self.package['dependencies']['react'] = specification

                # When / Then
                self.assertViolation(1, 'react')

    def test_givenDevDependencyRange_whenChecked_thenViolation(self):
        # Given
        self.package['devDependencies']['typescript'] = '>=5.9.3'

        # When / Then
        self.assertViolation(1, 'typescript')

    # ==================== RULE 2: LOCK FILE VERSION ====================

    def test_givenLockfileVersionTwo_whenChecked_thenViolation(self):
        # Given
        self.lock['lockfileVersion'] = 2

        # When / Then
        self.assertViolation(2, 'lockfileVersion')

    # ==================== RULE 3: REGISTRY ====================

    def test_givenNonRegistryResolvedUrl_whenChecked_thenViolation(self):
        sources = {
            'git': 'git+ssh://git@github.com/facebook/react.git#a1b2c3d',
            'tarball host': 'https://codeload.github.com/facebook/react/tar.gz/v19.3.1',
            'look-alike host': 'https://registry.npmjs.org.example.com/react/-/react-19.3.1.tgz',
            'plain http': 'http://registry.npmjs.org/react/-/react-19.3.1.tgz',
            'local file': 'file:../vendor/react-19.3.1.tgz',
        }
        for case, resolved in sources.items():
            with self.subTest(case):
                # Given
                self.lock['packages']['node_modules/react']['resolved'] = resolved

                # When / Then
                self.assertViolation(3, 'node_modules/react')

    def test_givenMirrorResolvedUrl_whenChecked_thenViolation(self):
        # Given: a user-level mirror rewrote the URL when the lock file was generated
        self.lock['packages']['node_modules/next']['resolved'] = (
            'https://npm-mirror.example.com/npm/next/-/next-16.5.0.tgz')

        # When / Then
        self.assertViolation(3, 'node_modules/next')

    def test_givenPackageWithoutResolved_whenChecked_thenViolation(self):
        # Given: a linked or workspace package has no registry tarball
        del self.lock['packages']['node_modules/react']['resolved']

        # When / Then
        self.assertViolation(3, 'node_modules/react')

    # ==================== RULE 4: INTEGRITY ====================

    def test_givenMissingIntegrity_whenChecked_thenViolation(self):
        # Given
        del self.lock['packages']['node_modules/react']['integrity']

        # When / Then
        self.assertViolation(4, 'node_modules/react')

    def test_givenSha1Integrity_whenChecked_thenViolation(self):
        # Given
        self.lock['packages']['node_modules/react']['integrity'] = 'sha1-' + 'A' * 27 + '='

        # When / Then
        self.assertViolation(4, 'node_modules/react')

    # ==================== RULE 5: INSTALL SCRIPTS ====================

    def test_givenUnreviewedInstallScript_whenChecked_thenViolation(self):
        # Given
        self.lock['packages']['node_modules/next']['hasInstallScript'] = True

        # When / Then
        self.assertViolation(5, 'node_modules/next')

    # ==================== RULE 6: FORBIDDEN SOURCE PATTERNS ====================

    def test_givenNextPublicReference_whenChecked_thenViolation(self):
        # Given
        self.files['frontend/src/server/config.ts'] = 'export const key = process.env.NEXT_PUBLIC_SECRET;\n'

        # When / Then
        self.assertViolation(6, 'NEXT_PUBLIC_')

    def test_givenDangerouslySetInnerHtml_whenChecked_thenViolation(self):
        # Given
        self.files['frontend/src/components/Payload.tsx'] = (
            'export const Payload = ({ html }: { html: string }) => '
            '<div dangerouslySetInnerHTML={{ __html: html }} />;\n')

        # When / Then
        self.assertViolation(6, 'dangerouslySetInnerHTML')

    def test_givenApiKeyHeaderInSource_whenChecked_thenViolation(self):
        spellings = {'canonical': "headers.set('X-Api-Key', key);\n",
                     'lower case': "headers.set('x-api-key', key);\n"}
        for case, code in spellings.items():
            with self.subTest(case):
                # Given
                self.files['frontend/src/server/backend/client.ts'] = code

                # When / Then
                self.assertViolation(6, 'X-Api-Key')

    def test_givenApiKeyHeaderInGeneratedTypeComment_whenChecked_thenNoViolation(self):
        # Given: openapi-typescript copies docs/openapi.yaml descriptions into JSDoc comments
        self.files['frontend/src/server/backend/types.gen.ts'] = (
            'export interface components {\n    /**\n'
            '     * @description The whole key for the X-Api-Key header of the machine API.\n'
            '     */\n    secret: string;\n}\n')

        # When
        violations = self.violations()

        # Then
        self.assertEqual([], violations)

    def test_givenApiKeyHeaderInGeneratedTypeCode_whenChecked_thenViolation(self):
        # Given: the exemption covers comment lines of the generated file only
        self.files['frontend/src/server/backend/types.gen.ts'] = (
            'export interface operations {\n    header: { "X-Api-Key": string };\n}\n')

        # When / Then
        self.assertViolation(6, 'X-Api-Key')

    def test_givenApiKeyHeaderSentenceConstant_whenChecked_thenNoViolation(self):
        # Given: the API key panel's one sentence that names the header (maintainer decision 2026-12-09)
        self.files['frontend/src/components/CreateApiKeyForm/copy.ts'] = (
            '/** The sentence of design E.12. */\n' + check_frontend.API_KEY_COPY_LINE + '\n')

        # When
        violations = self.violations()

        # Then
        self.assertEqual([], violations)

    def test_givenApiKeyHeaderSentenceElsewhere_whenChecked_thenViolation(self):
        cases = {
            'the same line in another file': ('frontend/src/components/ApiKeyTable/copy.ts', check_frontend.API_KEY_COPY_LINE + '\n'),
            'the line a second time in the copy file': ('frontend/src/components/CreateApiKeyForm/copy.ts',
                                                        check_frontend.API_KEY_COPY_LINE + '\n' + check_frontend.API_KEY_COPY_LINE + '\n'),
            'another line of the copy file': ('frontend/src/components/CreateApiKeyForm/copy.ts',
                                              check_frontend.API_KEY_COPY_LINE + "\nexport const HEADER = 'x-api-key';\n"),
            'the sentence under another name': ('frontend/src/components/CreateApiKeyForm/copy.ts',
                                                "export const HINT = 'Send it in the X-Api-Key header of the machine API.';\n"),
            'a request header in the copy file': ('frontend/src/components/CreateApiKeyForm/copy.ts',
                                                  check_frontend.API_KEY_COPY_LINE + "\nexport const init = { headers: { 'X-Api-Key': key } };\n"),
            'a request header in the backend client': ('frontend/src/server/backend/client.ts',
                                                       "await fetch(url, { headers: { 'X-Api-Key': key } });\n"),
        }
        for case, (path, code) in cases.items():
            with self.subTest(case):
                # Given
                self.files[path] = code
                try:
                    # When
                    violations = [v for v in self.violations() if v.rule == 6]
                finally:
                    del self.files[path]
                    (self.root / path).unlink()

                # Then
                self.assertEqual(1, len(violations), violations)
                self.assertIn('X-Api-Key', violations[0].message)

    # ==================== RULE 7: NODE PIN ====================

    def test_givenNvmrcMismatch_whenChecked_thenViolation(self):
        # Given
        self.files['frontend/.nvmrc'] = '26.12.0\n'

        # When / Then
        self.assertViolation(7, '26.12.0')

    # ==================== RULE 8: PEER-TREE WORKAROUNDS ====================

    def test_givenLegacyPeerDeps_whenChecked_thenViolation(self):
        # Given
        self.files['frontend/.npmrc'] = NPMRC + 'legacy-peer-deps=true\n'

        # When / Then
        self.assertViolation(8, 'legacy-peer-deps')

    def test_givenForceInNpmrc_whenChecked_thenViolation(self):
        spellings = {'true': 'force=true\n', 'false': 'force = false\n', 'upper case': 'FORCE=true\n'}
        for case, line in spellings.items():
            with self.subTest(case):
                # Given
                self.files['frontend/.npmrc'] = NPMRC + line

                # When / Then
                self.assertViolation(8, 'force')

    def test_givenOverridesKey_whenChecked_thenViolation(self):
        # Given
        self.package['overrides'] = {'ajv': '8.17.1'}

        # When / Then
        self.assertViolation(8, 'overrides')

    # ==================== RULE 9: AUDIT EXCEPTIONS ====================

    def test_givenValidAuditException_whenChecked_thenNoViolation(self):
        # Given
        self.files['frontend/audit-exceptions.json'] = json.dumps([EXCEPTION])

        # When
        violations = self.violations()

        # Then
        self.assertEqual([], violations)

    def test_givenExpiredAuditException_whenChecked_thenViolation(self):
        # Given
        self.files['frontend/audit-exceptions.json'] = json.dumps(
            [dict(EXCEPTION, reviewBy='2026-11-20', expires='2026-12-06')])

        # When / Then
        self.assertViolation(9, 'expired')

    def test_givenAuditExceptionMissingOwner_whenChecked_thenViolation(self):
        # Given
        entry = dict(EXCEPTION)
        del entry['owner']
        self.files['frontend/audit-exceptions.json'] = json.dumps([entry])

        # When / Then
        self.assertViolation(9, 'owner')

    def test_givenMalformedAuditExceptions_whenChecked_thenViolation(self):
        cases = {
            'beyond 90 days': (json.dumps([dict(EXCEPTION, expires='2027-03-08')]), '90 days'),
            'not a GHSA ID': (json.dumps([dict(EXCEPTION, advisory='CVE-2026-0001')]), 'GHSA'),
            'range version': (json.dumps([dict(EXCEPTION, version='^16.5.0')]), 'exact'),
            'invalid date': (json.dumps([dict(EXCEPTION, expires='2027-02-30')]), 'date'),
            'unknown field': (json.dumps([dict(EXCEPTION, approvedBy='someone')]), 'approvedBy'),
            'not an array': (json.dumps(EXCEPTION), 'array'),
            'not JSON': ('[{"advisory": ', 'JSON'),
        }
        for case, (text, fragment) in cases.items():
            with self.subTest(case):
                # Given
                self.files['frontend/audit-exceptions.json'] = text

                # When / Then
                self.assertViolation(9, fragment)

    # ==================== RULE 10: LICENCES ====================

    def test_givenUnknownLicence_whenChecked_thenViolation(self):
        # Given
        self.lock['packages']['node_modules/react']['license'] = 'SSPL-1.0'

        # When / Then
        self.assertViolation(10, 'SSPL-1.0')

    def test_givenMissingLicence_whenChecked_thenViolation(self):
        # Given
        del self.lock['packages']['node_modules/react']['license']

        # When / Then
        self.assertViolation(10, 'node_modules/react')

    def test_givenOrExpressionWithOneAllowedLicence_whenChecked_thenNoViolation(self):
        # Given
        self.lock['packages']['node_modules/react']['license'] = '(GPL-3.0-only OR MIT)'

        # When
        violations = self.violations()

        # Then
        self.assertEqual([], violations)

    def test_givenAndExpressionWithOneDisallowedLicence_whenChecked_thenViolation(self):
        # Given
        self.lock['packages']['node_modules/react']['license'] = 'MIT AND GPL-3.0-only'

        # When / Then
        self.assertViolation(10, 'MIT AND GPL-3.0-only')

    def test_givenExpressionsThatFailClosed_whenChecked_thenViolation(self):
        expressions = {
            'WITH exception': 'Apache-2.0 WITH LLVM-exception',
            'unbalanced parenthesis': '(MIT OR ISC',
            'lower-case operator': 'MIT or ISC',
            'trailing operator': 'MIT AND',
            'empty': '',
        }
        for case, expression in expressions.items():
            with self.subTest(case):
                # Given
                self.lock['packages']['node_modules/react']['license'] = expression

                # When / Then
                self.assertViolation(10, 'node_modules/react')

    def test_givenNestedExpression_whenChecked_thenEvaluatedWithPrecedence(self):
        cases = {
            'AND binds tighter than OR': ('GPL-3.0-only AND MIT OR ISC', True),
            'parentheses group the OR': ('GPL-3.0-only AND (MIT OR ISC)', False),
        }
        for case, (expression, allowed) in cases.items():
            with self.subTest(case):
                # Given
                self.lock['packages']['node_modules/react']['license'] = expression

                # When
                violations = [v for v in self.violations() if v.rule == 10]

                # Then
                self.assertEqual(allowed, not violations, violations)

    def test_givenLgplOutsideOptionalImgPackages_whenChecked_thenViolation(self):
        cases = {
            'runtime package that is not @img/sharp-*': ('node_modules/react', {}),
            '@img/sharp-* entry that is not optional': ('node_modules/@img/sharp-libvips-linuxmusl-x64',
                                                       {'optional': False}),
        }
        for case, (path, flags) in cases.items():
            with self.subTest(case):
                # Given
                self.lock = copy.deepcopy(LOCK)
                self.lock['packages'][path]['license'] = 'LGPL-3.0-or-later'
                self.lock['packages'][path].update(flags)

                # When / Then
                self.assertViolation(10, path)

    def test_givenDevOnlyLicenceOnRuntimePackage_whenChecked_thenViolation(self):
        # Given
        self.lock['packages']['node_modules/react']['license'] = 'MPL-2.0'

        # When / Then
        self.assertViolation(10, 'MPL-2.0')

    def test_givenDevOnlyLicenceOnDevOptionalPackage_whenChecked_thenNoViolation(self):
        # Given: devOptional entries (Playwright, an optional peer of next) count as development
        self.lock['packages']['node_modules/playwright']['license'] = 'MPL-2.0'

        # When
        violations = self.violations()

        # Then
        self.assertEqual([], violations)

    # ==================== SUMMARY TESTS ====================

    def test_givenSummaryRequested_whenRun_thenLicenceReportWritten(self):
        # Given
        self.violations()

        # When
        with contextlib.redirect_stdout(io.StringIO()), contextlib.redirect_stderr(io.StringIO()):
            status = check_frontend.main(['--root', str(self.root), '--summary', '--today', '2026-12-07'])

        # Then
        self.assertEqual(0, status)
        report = json.loads((self.root / 'frontend/build/reports/frontend-licences.json').read_text('utf-8'))
        self.assertEqual(9, report['packages'])
        self.assertEqual({'MIT': 2, 'CC-BY-4.0': 1, 'LGPL-3.0-or-later': 1,
                          'Apache-2.0 AND LGPL-3.0-or-later': 1}, report['runtime']['counts'])
        self.assertEqual(['@img/sharp-libvips-linuxmusl-x64', '@img/sharp-win32-x64', 'caniuse-lite'],
                         [entry['name'] for entry in report['runtime']['nonMit']])
        self.assertEqual({'Apache-2.0': 2, 'MPL-2.0': 1, '(MIT OR CC0-1.0)': 1},
                         report['development']['counts'])

    def test_givenViolation_whenRun_thenExitStatusOne(self):
        # Given
        self.package['dependencies']['next'] = '^16.5.0'
        self.violations()

        # When
        with contextlib.redirect_stdout(io.StringIO()), contextlib.redirect_stderr(io.StringIO()):
            status = check_frontend.main(['--root', str(self.root), '--today', '2026-12-07'])

        # Then
        self.assertEqual(1, status)


class NoticesRuleTest(unittest.TestCase):
    """Rule 11: the image's third-party notices cover every runtime lock entry (F.4 review, U1)."""

    RUNTIME = ('node_modules/next', 'node_modules/react', 'node_modules/caniuse-lite',
               'node_modules/@img/sharp-libvips-linuxmusl-x64', 'node_modules/@img/sharp-win32-x64')

    def setUp(self):
        self.directory = tempfile.TemporaryDirectory()
        self.root = Path(self.directory.name)
        self.frontend = self.root / 'frontend'
        self.frontend.mkdir()
        self.lock = copy.deepcopy(LOCK)

    def tearDown(self):
        self.directory.cleanup()

    def manifest(self):
        def item(path, **extra):
            return dict({'path': path, 'name': path.rsplit('node_modules/', 1)[-1], 'version': '1.0.0',
                         'license': 'MIT'}, **extra)
        return {
            'included': [item(path, licenceFiles=[f'{path}/LICENSE']) for path in self.RUNTIME[:3]],
            'notShipped': [item(self.RUNTIME[3], reason='not shipped')],
            'notInstalled': [item(self.RUNTIME[4], reason='optional, not installed on this platform')],
            'fonts': [{'name': 'Atkinson Hyperlegible Next', 'version': '2.001', 'license': 'OFL-1.1'},
                      {'name': 'JetBrains Mono', 'version': '2.304', 'license': 'OFL-1.1'}],
            'problems': [],
        }

    def rule_11(self, manifest=None, error=None, installed=True, require_installed=False):
        if installed:
            (self.frontend / 'node_modules').mkdir(exist_ok=True)
        calls = []

        def runner(directory):
            calls.append(directory)
            return (None, error) if error is not None else (manifest, None)
        violations = [v for v in check_frontend.check(self.root, TODAY, require_installed, runner) if v.rule == 11]
        self.assertEqual([self.frontend] if installed else [], calls)
        return violations

    def assertRule11(self, fragment, **kwargs):
        violations = self.rule_11(**kwargs)
        self.assertTrue(any(fragment in str(violation) for violation in violations),
                        f'expected rule 11 with "{fragment}", got {violations}')

    def write_lock(self):
        (self.frontend / 'package-lock.json').write_text(json.dumps(self.lock), encoding='utf-8')
        (self.frontend / 'package.json').write_text(json.dumps(PACKAGE), encoding='utf-8')

    # ==================== RULE 11: NOTICES ====================

    def test_givenEveryRuntimeEntryClassified_whenChecked_thenNoViolation(self):
        # Given
        self.write_lock()

        # When
        violations = self.rule_11(self.manifest())

        # Then
        self.assertEqual([], violations)

    def test_givenRuntimeEntryLeftOut_whenChecked_thenViolation(self):
        # Given: react is missing from the generator's output
        self.write_lock()
        manifest = self.manifest()
        manifest['included'] = [item for item in manifest['included'] if item['path'] != 'node_modules/react']

        # When / Then
        self.assertRule11('runtime lock entry node_modules/react is missing from the notices', manifest=manifest)

    def test_givenGeneratorProblem_whenChecked_thenViolation(self):
        # Given: the generator found a shipped package without a licence file
        self.write_lock()
        manifest = self.manifest()
        manifest['problems'] = ['node_modules/react has no licence file']

        # When / Then
        self.assertRule11('the generator reports: node_modules/react has no licence file', manifest=manifest)

    def test_givenMisclassifiedEntries_whenChecked_thenViolation(self):
        cases = {
            'included without licence text': (lambda m: m['included'][0].update(licenceFiles=[]),
                                              'node_modules/next is included without licence text'),
            'not shipped but traced': (lambda m: m['notShipped'].append(m['included'].pop(1)),
                                       'node_modules/react is listed as not shipped'),
            'required called not installed': (lambda m: m['notInstalled'].append(m['included'].pop(1)),
                                              'node_modules/react is listed as not installed'),
            'listed twice': (lambda m: m['included'].append(dict(m['included'][0])),
                             'node_modules/next is listed 2 times'),
            'development package listed': (lambda m: m['included'].append(
                {'path': 'node_modules/typescript', 'licenceFiles': ['LICENSE.txt']}),
                'node_modules/typescript, which is not a runtime lock entry'),
            'font missing': (lambda m: m.update(fonts=m['fonts'][1:]),
                             'the Atkinson Hyperlegible Next font and its licence are missing'),
        }
        for label, (mutate, fragment) in cases.items():
            with self.subTest(label):
                # Given
                self.write_lock()
                manifest = self.manifest()
                mutate(manifest)

                # When / Then
                self.assertRule11(fragment, manifest=manifest)

    def test_givenGeneratorCannotRun_whenChecked_thenViolation(self):
        # Given
        self.write_lock()

        # When / Then
        self.assertRule11('node is not installed', error='node is not installed')

    def test_givenNodeModulesMissing_whenCheckedWithAndWithoutRequirement_thenOnlyRequiredFails(self):
        # Given
        self.write_lock()

        # When
        optional = self.rule_11(installed=False, require_installed=False)
        required = self.rule_11(installed=False, require_installed=True)

        # Then
        self.assertEqual([], optional)
        self.assertTrue(any('run npm ci first' in str(violation) for violation in required), required)

    @unittest.skipUnless(shutil.which('node'), 'needs Node.js to run frontend/scripts/third-party-notices.mjs')
    def test_givenRealGeneratorOnFixture_whenPackageHasNoLicenceFile_thenViolation(self):
        # Given: the committed generator, a lock with one runtime package installed without a licence file
        (self.frontend / 'scripts').mkdir()
        shutil.copy(ROOT / 'frontend' / check_frontend.NOTICES_GENERATOR, self.frontend / 'scripts')
        fonts = self.frontend / 'src' / 'styles' / 'fonts'
        fonts.mkdir(parents=True)
        for licence in ('AtkinsonHyperlegibleNext-OFL.txt', 'JetBrainsMono-OFL.txt'):
            (fonts / licence).write_text('SIL OPEN FONT LICENSE Version 1.1\n', encoding='utf-8')
        self.lock['packages'] = {'': self.lock['packages'][''], 'node_modules/left-pad': registry_entry('left-pad', '1.3.0')}
        self.write_lock()
        package = self.frontend / 'node_modules' / 'left-pad'
        package.mkdir(parents=True)
        (package / 'package.json').write_text('{"version": "1.3.0"}', encoding='utf-8')

        # When
        violations = [v for v in check_frontend.check(self.root, TODAY) if v.rule == 11]

        # Then
        self.assertTrue(any('node_modules/left-pad has no licence file' in str(v) for v in violations), violations)

        # and with its licence file the notices are complete
        (package / 'LICENSE').write_text('MIT License\n', encoding='utf-8')
        self.assertEqual([], [v for v in check_frontend.check(self.root, TODAY) if v.rule == 11])


if __name__ == '__main__':
    unittest.main()
