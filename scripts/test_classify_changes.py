"""Unit tests for scripts/classify-changes.py, the path filter of the Verify workflow, and for the
Verify workflow's use of it: the jobs each class skips, the build job's acceptance of exactly those
skips, and scans that keep the dashboard-only and documentation-site-only classes safe."""
import contextlib
import importlib.util
import io
import re
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

import test_ci_cache_workflows as reader

spec = importlib.util.spec_from_file_location(
    'classify_changes', Path(__file__).with_name('classify-changes.py'))
classify_changes = importlib.util.module_from_spec(spec)
spec.loader.exec_module(classify_changes)

ROOT = Path(__file__).resolve().parent.parent


class ClassifyChangesTest(unittest.TestCase):

    # ==================== DECISION TESTS ====================

    def test_givenDocumentationOnlyChanges_whenDecided_thenDocsOnly(self):
        cases = {
            'one guide': ['docs/testing.md'],
            'root documents': ['README.md', 'CONTRIBUTING.md', 'AGENTS.md', 'SECURITY.md'],
            'nested guide and records': ['docs/operations/backup-restore.md', 'docs/dependency-review.md',
                                         'docs/stack-versions.md', 'docs/configuration.md'],
            'frontend and infrastructure notes': ['frontend/README.md', 'infrastructure/README.md'],
        }
        for case, paths in cases.items():
            with self.subTest(case):
                # When
                documentation_only, _ = classify_changes.decide(paths)

                # Then
                self.assertTrue(documentation_only)

    def test_givenChangeThatABuildTestOrScriptReads_whenDecided_thenFullRun(self):
        cases = {
            'code only': ['backend/src/main/java/com/hookrelay/Application.java'],
            'mixed docs and code': ['docs/testing.md', 'backend/build.gradle.kts'],
            'workflow': ['README.md', '.github/workflows/verify.yml'],
            'OpenAPI contract (Gradle test input)': ['docs/openapi.yaml'],
            'receiver guide (Gradle test input)': ['docs/receiving-webhooks.md'],
            'observability guide (Gradle test input)': ['docs/observability.md'],
            'identity operations (Gradle test input)': ['docs/identity-operations.md'],
            'runbook (Gradle test input)': ['docs/runbooks/outbox-backlog.md'],
            'runbook index (Gradle test input)': ['docs/runbooks/README.md'],
            'Postman collection (Gradle test input)': ['postman/HookRelay API.postman_collection.json'],
            'Postman guide (Gradle test input)': ['postman/README.md'],
            'deployment guide (Azure host check)': ['deploy/azure/README.md'],
            'deployment readme': ['deploy/README.md'],
            'benchmark guide next to scripts': ['scripts/bench/README.md'],
            'diagram source': ['docs/diagrams/delivery.mmd'],
            'script': ['scripts/check-docs-placeholders.py'],
            'dashboard source': ['frontend/README.md', 'frontend/src/app/page.tsx'],
            'dashboard lock file': ['frontend/package-lock.json'],
            'dashboard npm settings': ['frontend/.npmrc'],
            'docs site package': ['docs-site/package.json'],
            'docs site lock file': ['docs-site/package-lock.json'],
            'docs site component': ['docs-site/src/content/docs/index.mdx', 'docs-site/src/components/Claim.astro'],
            'docs site readme': ['docs-site/README.md'],
            'docs site check': ['docs-site/scripts/scan-dist.ts'],
            'no changes': [],
            'blank lines only': ['', '  '],
        }
        for case, paths in cases.items():
            with self.subTest(case):
                # When
                documentation_only, lines = classify_changes.decide(paths)

                # Then
                self.assertFalse(documentation_only, lines)

    def test_givenBrandRegistryChange_whenClassified_thenFullRunWithTheBrandReason(self):
        for path in ('brand/brand.json', 'brand/README.md', 'brand/tokens/theme.dark.tokens.json'):
            with self.subTest(path=path):
                # When
                documentation_only, reason = classify_changes.classify(path)

                # Then: every surface's generated outputs, the brand check and the rehearsal read it
                self.assertFalse(documentation_only)
                self.assertIn('brand registry', reason)

    def test_givenMixedChange_whenDecided_thenEveryPathExplained(self):
        # When
        _, lines = classify_changes.decide(['docs/testing.md', 'docs/openapi.yaml'])

        # Then
        self.assertEqual(['docs  docs/testing.md: read by the documentation checks only',
                          'full  docs/openapi.yaml: not a Markdown file'], lines)

    def test_givenGradleTestInputsOfTheBuild_whenClassified_thenNoneIsDocumentationOnly(self):
        # Given: every repository file and directory backend/build.gradle.kts declares as a task input
        build = (ROOT / 'backend' / 'build.gradle.kts').read_text(encoding='utf-8')
        inputs = re.findall(r'inputs\.(file|dir)\(rootProject\.file\("\.\./([^"]+)"\)\)', build)
        self.assertGreaterEqual(len(inputs), 5)

        # When / Then: changing such a file, or a Markdown file in such a directory, needs the full run
        for kind, path in inputs:
            changed = path if kind == 'file' else f'{path}/README.md'
            with self.subTest(changed):
                self.assertFalse(classify_changes.classify(changed)[0])

    # ==================== COMMAND TESTS ====================

    def test_givenOutputFile_whenMainRuns_thenDecisionAppended(self):
        with tempfile.TemporaryDirectory() as tmp:
            # Given
            output_file = Path(tmp) / 'github-output'
            output_file.write_text('earlier=1\n')
            stdin, stdout = sys.stdin, io.StringIO()
            sys.stdin = io.StringIO('docs/testing.md\nREADME.md\n')
            try:
                # When
                with contextlib.redirect_stdout(stdout):
                    status = classify_changes.main(['--output', str(output_file)])
            finally:
                sys.stdin = stdin

            # Then
            self.assertEqual(0, status)
            results = ('docs_site=false\nmarketing_site=false\ndocs_quickstart=false\nfrontend_or_docs_site_only=true\n'
                       'docs_site_only=true\ndocs_only=true\n')
            self.assertEqual('earlier=1\n' + results, output_file.read_text())
            self.assertTrue(stdout.getvalue().endswith(results))

    # ==================== DOCUMENTATION SITE TESTS ====================

    def test_givenDocsSiteChangeOnly_whenClassified_thenDocsSiteJobsOnly(self):
        cases = {
            'a page': ['docs-site/src/content/docs/quickstart.mdx'],
            'a sample': ['docs-site/samples/python/verify.py'],
            'pages, samples and a guide': ['docs-site/src/content/docs/index.mdx', 'docs-site/samples/go/verify.go',
                                           'docs/testing.md'],
        }
        for case, paths in cases.items():
            with self.subTest(case):
                # When
                documentation_only, _ = classify_changes.decide(paths)

                # Then: the backend and dashboard jobs are skipped, the docs-site gates run
                self.assertTrue(documentation_only)
                self.assertTrue(classify_changes.docs_site_needed(paths, documentation_only))

    def test_givenContractSourceOrFullRun_whenClassified_thenDocsSiteGatesRunWithEverything(self):
        for paths in (['docs/openapi.yaml'], ['docs/receiving-webhooks.md'], ['docs-site/package.json'],
                      ['backend/build.gradle.kts']):
            with self.subTest(paths[0]):
                # When
                documentation_only, _ = classify_changes.decide(paths)

                # Then
                self.assertFalse(documentation_only)
                self.assertTrue(classify_changes.docs_site_needed(paths, documentation_only))

    def test_givenPublishedOrCheckedRepositoryFile_whenClassified_thenDocsSiteGatesRun(self):
        # Given: documentation-only files that the site publishes (SECURITY.md) or its checks read
        for path in ('SECURITY.md', 'docs/design/dashboard.md'):
            with self.subTest(path):
                # When
                documentation_only, _ = classify_changes.decide([path])

                # Then
                self.assertTrue(documentation_only)
                self.assertTrue(classify_changes.docs_site_needed([path], documentation_only))

    def test_givenEveryEntryOfPublicSources_whenClassified_thenDocsSiteGatesRun(self):
        # Given: the lists of docs-site/public-sources.json, as the classifier reads them
        inputs = classify_changes.docs_site_inputs()
        self.assertIn('SECURITY.md', inputs)
        for entry in inputs:
            path = entry + 'x.md' if entry.endswith('/') else entry
            with self.subTest(path):
                # When
                documentation_only, _ = classify_changes.decide([path])

                # Then
                self.assertTrue(classify_changes.docs_site_needed([path], documentation_only))

    def test_givenMarkdownOutsideTheSite_whenClassified_thenNoDocsSiteGates(self):
        # When
        documentation_only, _ = classify_changes.decide(['docs/testing.md', 'README.md'])

        # Then
        self.assertTrue(documentation_only)
        self.assertFalse(classify_changes.docs_site_needed(['docs/testing.md', 'README.md'], documentation_only))

    # ==================== MARKETING SITE TESTS ====================

    def test_givenMarketingSiteContentOnly_whenClassified_thenMarketingGatesOnly(self):
        cases = {
            'the copy registry': ['marketing-site/src/content/home.ts'],
            'copy and a guide': ['marketing-site/src/content/pages.ts', 'docs/testing.md'],
        }
        for case, paths in cases.items():
            with self.subTest(case):
                # When
                documentation_only, _ = classify_changes.decide(paths)

                # Then: the backend, dashboard and docs jobs are skipped, the marketing gates run
                self.assertTrue(documentation_only)
                self.assertTrue(classify_changes.marketing_site_needed(paths, documentation_only))
                self.assertFalse(classify_changes.docs_site_needed(paths, documentation_only))

    def test_givenMarketingSiteCodeOrSharedInput_whenClassified_thenFullRunWithTheMarketingGates(self):
        for path in ('marketing-site/package.json', 'marketing-site/src/components/Listing.astro', 'marketing-site/README.md',
                     'docs-site/package.json', 'docs-site/package-lock.json', 'docs-site/deploy/package-lock.json',
                     'docs-site/scripts/lib/internal-references.ts', 'docs-site/scripts/lib/tar.ts', 'frontend/scripts/audit-gate.mjs',
                     'scripts/marketing-site-sbom.sh', 'scripts/marketing-site-secret-scan.sh', 'scripts/trivy-summary.py',
                     '.github/workflows/marketing-site-gates.yml'):
            with self.subTest(path):
                # When
                documentation_only, _ = classify_changes.decide([path])

                # Then
                self.assertFalse(documentation_only)
                self.assertTrue(classify_changes.marketing_site_needed([path], documentation_only))

    def test_givenBrandRegistryChange_whenClassified_thenEverySiteOutputIsSet(self):
        for path in ('brand/brand.json', 'brand/README.md'):
            with self.subTest(path):
                # When
                documentation_only, _ = classify_changes.decide([path])

                # Then
                self.assertTrue(classify_changes.marketing_site_needed([path], documentation_only))
                self.assertTrue(classify_changes.docs_site_needed([path], documentation_only))
                self.assertTrue(classify_changes.docs_quickstart_needed([path], documentation_only))

    def test_givenEverySharedMarketingInput_whenLookedUp_thenItExists(self):
        root = Path(classify_changes.__file__).resolve().parent.parent
        for entry in classify_changes.MARKETING_SITE_INPUTS:
            with self.subTest(entry):
                self.assertTrue((root / entry).exists(), entry)

    def test_givenMarkdownOutsideTheSites_whenClassified_thenNoMarketingGates(self):
        # When
        documentation_only, _ = classify_changes.decide(['docs/testing.md', 'README.md'])

        # Then
        self.assertTrue(documentation_only)
        self.assertFalse(classify_changes.marketing_site_needed(['docs/testing.md', 'README.md'], documentation_only))

    # ==================== SCRIPTED QUICKSTART TESTS ====================

    def test_givenCodeOrConfigurationChange_whenClassified_thenScriptedQuickstartRuns(self):
        # Given: changes the quickstart depends on outside its own files: the dashboard's labels and
        # routes, the backend, the stack's Compose, Caddy and Keycloak files, the site's build and
        # components, the receiver contract
        paths = ('frontend/src/components/DeliveryFilters/DeliveryFilters.tsx', 'frontend/src/lib/labels.ts',
                 'backend/src/main/java/com/hookrelay/event/EventController.java', 'deploy/compose.smoke.yml',
                 'deploy/caddy/Caddyfile.smoke', 'deploy/keycloak/bin/render-realm.py', 'docs/receiving-webhooks.md',
                 'docs-site/astro.config.mjs', 'docs-site/src/components/Sample.astro', 'docs-site/scripts/lib/html.ts',
                 'docs-site/public-sources.json', 'docs-site/.nvmrc')
        for path in paths:
            with self.subTest(path):
                # When
                documentation_only, _ = classify_changes.decide([path])

                # Then
                self.assertTrue(classify_changes.docs_quickstart_needed([path], documentation_only))

    def test_givenQuickstartPageOrSampleOnly_whenClassified_thenDocumentationOnlyAndScriptedQuickstartRuns(self):
        for path in ('docs-site/src/content/docs/quickstart.mdx', 'docs-site/samples/java/requests/SendEvent.java',
                     'docs-site/samples/shell/verify.sh'):
            with self.subTest(path):
                # When
                documentation_only, _ = classify_changes.decide([path])

                # Then: the backend's jobs are skipped, the scripted quickstart runs on the images job's images
                self.assertTrue(documentation_only)
                self.assertTrue(classify_changes.docs_quickstart_needed([path], documentation_only))

    def test_givenEveryQuickstartInput_whenLookedUp_thenItExistsAndRunsTheQuickstart(self):
        for entry in classify_changes.QUICKSTART_INPUTS:
            with self.subTest(entry):
                path = entry + 'x' if entry.endswith('/') else entry
                self.assertTrue((ROOT / entry).exists())
                self.assertTrue(classify_changes.docs_quickstart_needed([path], classify_changes.decide([path])[0]))

    def test_givenDocumentationOnlyChangeOutsideTheQuickstart_whenClassified_thenNoScriptedQuickstart(self):
        for paths in (['docs-site/src/content/docs/index.mdx'], ['docs/testing.md', 'README.md'],
                      ['docs-site/src/content/docs/guides/dashboard-tour.mdx']):
            with self.subTest(paths):
                # When
                documentation_only, _ = classify_changes.decide(paths)

                # Then
                self.assertTrue(documentation_only)
                self.assertFalse(classify_changes.docs_quickstart_needed(paths, documentation_only))

    def test_givenEmptyChangeList_whenClassified_thenFullRunWithTheScriptedQuickstart(self):
        # When
        documentation_only, _ = classify_changes.decide([])

        # Then
        self.assertFalse(documentation_only)
        self.assertTrue(classify_changes.docs_quickstart_needed([], documentation_only))

    # ==================== DASHBOARD AND DOCUMENTATION SITE ONLY TESTS ====================

    def test_givenDashboardOrDocsSiteChangesOnly_whenClassified_thenBackendTestsAreSkippable(self):
        cases = {
            'a dashboard source': ['frontend/src/app/page.tsx'],
            'the dashboard lock file (a Dependabot update)': ['frontend/package.json', 'frontend/package-lock.json'],
            'a dashboard end-to-end spec': ['frontend/e2e/a11y.spec.ts'],
            'the docs site package': ['docs-site/package.json', 'docs-site/package-lock.json'],
            'a docs site check and a guide': ['docs-site/scripts/check-claims.ts', 'docs/testing.md'],
            'dashboard and docs site together': ['frontend/src/lib/labels.ts', 'docs-site/src/components/Claim.astro'],
        }
        for case, paths in cases.items():
            with self.subTest(case):
                # When
                documentation_only, _ = classify_changes.decide(paths)

                # Then: not documentation-only, but no path that the Gradle build or a backend test reads
                self.assertFalse(documentation_only)
                self.assertTrue(classify_changes.frontend_or_docs_site_only(paths, documentation_only))

    def test_givenAnyOtherPath_whenClassified_thenBackendTestsRun(self):
        cases = {
            'backend source': ['backend/src/main/java/com/hookrelay/Application.java'],
            'dashboard and backend': ['frontend/src/app/page.tsx', 'backend/build.gradle.kts'],
            'docs site and a script': ['docs-site/package.json', 'scripts/check-docs-site.py'],
            'deployment file': ['deploy/compose.prod.yml'],
            'Postman collection': ['postman/HookRelay API.postman_collection.json'],
            'Keycloak local realm': ['config/keycloak/hookrelay-realm.local.json'],
            'workflow': ['frontend/src/app/page.tsx', '.github/workflows/verify.yml'],
            'marketing site code': ['frontend/src/app/page.tsx', 'marketing-site/package.json'],
            'brand registry': ['docs-site/src/brand.ts', 'brand/brand.json'],
            'OpenAPI contract': ['docs/openapi.yaml'],
            'Gradle test input in Markdown': ['frontend/src/app/page.tsx', 'docs/runbooks/outbox-backlog.md'],
            'a name that only starts like the dashboard': ['frontend-tools/x.ts'],
            'a name that only starts like the site': ['docs-site.json'],
            'no changes': [],
        }
        for case, paths in cases.items():
            with self.subTest(case):
                # When
                documentation_only, _ = classify_changes.decide(paths)

                # Then
                self.assertFalse(classify_changes.frontend_or_docs_site_only(paths, documentation_only))

    def test_givenDocsSiteChangesOnly_whenClassified_thenDashboardAndStackJobsAreSkippable(self):
        cases = {
            'the docs site package': ['docs-site/package.json', 'docs-site/package-lock.json'],
            'a component and a guide': ['docs-site/src/components/Claim.astro', 'docs/testing.md'],
            'a page (documentation-only as well)': ['docs-site/src/content/docs/index.mdx'],
        }
        for case, paths in cases.items():
            with self.subTest(case):
                # When
                documentation_only, _ = classify_changes.decide(paths)

                # Then
                self.assertTrue(classify_changes.docs_site_only(paths, documentation_only))
                self.assertTrue(classify_changes.frontend_or_docs_site_only(paths, documentation_only))

    def test_givenDashboardOrOtherChange_whenClassified_thenDashboardAndStackJobsRun(self):
        for paths in (['frontend/src/app/page.tsx'], ['docs-site/package.json', 'frontend/package.json'],
                      ['backend/src/main/java/com/hookrelay/Application.java'], ['docs-site/package.json', 'deploy/compose.prod.yml'],
                      ['docs-site.json'], []):
            with self.subTest(paths):
                # When
                documentation_only, _ = classify_changes.decide(paths)

                # Then
                self.assertFalse(classify_changes.docs_site_only(paths, documentation_only))

    def test_givenAnyChange_whenClassified_thenEachNarrowerClassImpliesTheWiderOne(self):
        # Given: one path of every kind, alone and in pairs
        kinds = ['docs/testing.md', 'docs-site/src/content/docs/index.mdx', 'docs-site/package.json', 'frontend/src/app/page.tsx',
                 'frontend/README.md', 'backend/build.gradle.kts', 'scripts/classify-changes.py', 'docs/openapi.yaml']
        for paths in [[kind] for kind in kinds] + [[a, b] for a in kinds for b in kinds if a < b]:
            with self.subTest(paths):
                # When
                documentation_only, _ = classify_changes.decide(paths)
                site_only = classify_changes.docs_site_only(paths, documentation_only)
                dashboard_or_site = classify_changes.frontend_or_docs_site_only(paths, documentation_only)

                # Then: documentation-only implies site-only implies dashboard-or-site-only
                self.assertTrue(not documentation_only or site_only)
                self.assertTrue(not site_only or dashboard_or_site)

    def test_givenCommittedRepository_whenBackendScanned_thenNothingReadsTheDashboardOrTheDocsSite(self):
        # When
        violations = backend_reads_of_dashboard_or_site(ROOT)

        # Then
        self.assertEqual([], violations)

    def test_givenBackendFileNamingTheDashboardOrSite_whenScanned_thenViolationReported(self):
        cases = {
            'a test reading a dashboard file': ('src/test/java/x/ReadsDashboardTest.java',
                                                'class X { Path p = Path.of("../frontend/package.json"); }'),
            'a test reading the site by parts': ('src/test/java/x/ReadsSiteTest.java',
                                                 'class X { Path p = root.resolve("docs-site").resolve("claims.json"); }'),
            'a Gradle input of the site': ('build.gradle.kts', 'tasks.test { inputs.dir(rootProject.file("../docs-site/samples")) }'),
            'a resource naming the dashboard': ('src/main/resources/application.yml', 'path: ../frontend/public\n'),
            'a Gradle input after a glob string': ('build.gradle.kts', 'val x = fileTree(".").include("**/*.java")\n'
                                                   'tasks.test { inputs.dir(rootProject.file("../frontend/src")) }\n'
                                                   'val y = "*/"\n'),
            'a read after a URL on the same line': ('src/test/java/x/UrlTest.java',
                                                    'class X { String u = "https://x.test"; Path p = Path.of("../docs-site/x"); }'),
        }
        for case, (relative, content) in cases.items():
            with self.subTest(case), tempfile.TemporaryDirectory() as tmp:
                # Given: a backend/ whose only file names the dashboard or the site outside a comment
                backend = Path(tmp) / 'backend'
                (backend / relative).parent.mkdir(parents=True)
                (backend / relative).write_text(content, encoding='utf-8')

                # When
                violations = backend_reads_of_dashboard_or_site(Path(tmp), minimum=0)

                # Then
                self.assertEqual(1, len(violations), violations)

    def test_givenBackendCommentOrKeycloakFrontendUrl_whenScanned_thenNoViolation(self):
        with tempfile.TemporaryDirectory() as tmp:
            # Given: what the backend legitimately says (Javadoc naming the site, Keycloak's frontend URL)
            backend = Path(tmp) / 'backend' / 'src' / 'main' / 'java'
            backend.mkdir(parents=True)
            (backend / 'Brand.java').write_text('/** Change with {@code docs-site/src/brand.ts}. */\n'
                                                'class Brand { // see "frontend/" too\n'
                                                '  String url = keycloak.frontendUrl("/x"); String env = "DEBIAN_FRONTEND"; }\n',
                                                encoding='utf-8')

            # When / Then
            self.assertEqual([], backend_reads_of_dashboard_or_site(Path(tmp), minimum=0))

    def test_givenCommittedRepository_whenStackJobInputsScanned_thenNothingReadsTheDocsSite(self):
        # When
        violations, scripts = stack_reads_of_site(ROOT, reader.load('verify.yml'))

        # Then: the harnesses of the four jobs (and what they load) were all found and read
        self.assertEqual([], violations)
        for script in ('verify-dashboard-e2e.py', 'verify-compose-prod.py', 'verify-compose.py', 'verify-observability.py',
                       'verify-postgres-image.py', 'ci-images.py', 'check-frontend.py', 'npm_lock_policy.py'):
            self.assertIn(script, scripts)

    def test_givenStackJobInputNamingTheSite_whenScanned_thenViolationReported(self):
        for relative in ('scripts/verify-compose-prod.py', 'scripts/smoke-receiver.py', 'frontend/e2e/support.ts',
                         'deploy/compose.prod.yml', 'postman/newman/Dockerfile', 'deploy/bin/render-secrets.sh',
                         'scripts/npm_lock_policy.py', 'docker-compose.yml'):
            with self.subTest(relative), tempfile.TemporaryDirectory() as tmp:
                # Given: a copy of the inputs in which one file reads docs-site/
                root = Path(tmp)
                workflow = reader.Workflow(ROOT / '.github' / 'workflows' / 'verify.yml')
                for name in ('verify-dashboard-e2e.py', 'verify-compose-prod.py', 'verify-compose.py', 'smoke-receiver.py',
                             'ci-images.py', 'verify-observability.py', 'verify-postgres-image.py', 'check-frontend.py',
                             'npm_lock_policy.py'):
                    (root / 'scripts').mkdir(exist_ok=True)
                    (root / 'scripts' / name).write_text((ROOT / 'scripts' / name).read_text(encoding='utf-8'), encoding='utf-8')
                target = root / relative
                target.parent.mkdir(parents=True, exist_ok=True)
                reference = ("\nCLAIMS = ROOT / 'docs-site' / 'claims.json'\n" if relative.endswith('.py')
                             else '\n# reads ../docs-site/claims.json\n')
                target.write_text((target.read_text(encoding='utf-8') if target.exists() else '') + reference,
                                  encoding='utf-8')

                # When
                violations, _ = stack_reads_of_site(root, workflow)

                # Then
                self.assertEqual([relative], violations)

    def test_givenImagesJob_whenBuildContextsRead_thenNoImageIsBuiltFromTheDocsSite(self):
        # When
        contexts = image_build_contexts(reader.load('verify.yml'))

        # Then: the stack jobs run these images, so the site must be in none of them (no context,
        # no extra --build-context, no -f)
        self.assertEqual(['backend', 'frontend', 'deploy/postgres', 'deploy/keycloak', 'postman/newman'], contexts)
        self.assertNotIn('docs-site', image_build_step(reader.load('verify.yml')).run)


class VerifyPathFilterWorkflowTest(unittest.TestCase):
    """The Verify workflow's use of the two narrower classes, and the build job's acceptance of them."""

    def setUp(self):
        self.verify = reader.load('verify.yml')

    def _condition(self, name):
        return self.verify.jobs[name].condition or ''

    # ==================== CONDITIONS ====================

    def test_givenClassifier_whenChangesJobRead_thenEveryClassIsAnOutputAndEveryOtherEventRunsEverything(self):
        # When
        changes = self.verify.jobs['changes']
        text = '\n'.join(changes.lines)

        # Then
        for output in ('marketing_site', 'frontend_or_docs_site_only', 'docs_site_only'):
            self.assertIn(f'{output}: ${{{{ steps.classify.outputs.{output} }}}}', text)
        self.assertIn("printf 'marketing_site=true\\n' >> \"$GITHUB_OUTPUT\"", text)
        self.assertIn("printf 'frontend_or_docs_site_only=false\\ndocs_site_only=false\\n' >> \"$GITHUB_OUTPUT\"", text)

    def test_givenBackendTestShards_whenConditionsRead_thenSkippedOnlyForTheDashboardOrDocsSiteClass(self):
        for name in SHARD_JOBS:
            with self.subTest(name):
                self.assertEqual("!cancelled() && needs.changes.outputs.docs_only != 'true' "
                                 "&& needs.changes.outputs.frontend_or_docs_site_only != 'true'", self._condition(name))

    def test_givenStackJobs_whenConditionsRead_thenSkippedOnlyForTheDocsSiteClass(self):
        for name in STACK_JOBS:
            with self.subTest(name):
                self.assertIn("needs.changes.outputs.docs_only != 'true' && needs.changes.outputs.docs_site_only != 'true'",
                              self._condition(name))

    def test_givenEveryOtherJob_whenConditionsRead_thenNoneUsesTheNarrowerClasses(self):
        for name, job in self.verify.jobs.items():
            if name in SHARD_JOBS + STACK_JOBS + ('changes', 'build'):
                continue
            with self.subTest(name):
                self.assertNotIn('frontend_or_docs_site_only', '\n'.join(job.lines))
                self.assertNotIn('docs_site_only', '\n'.join(job.lines))

    def test_givenBuildJob_whenResultsCheckRead_thenItRunsWheneverTheShardsRun(self):
        # When
        steps = self.verify.jobs['build'].steps
        conditions = [step.condition for step in steps[1:]]

        # Then
        self.assertEqual(["needs.changes.outputs.docs_only != 'true' && needs.changes.outputs.frontend_or_docs_site_only != 'true'"] * 2,
                         conditions)

    # ==================== BUILD JOB ====================

    def _build(self, **overrides):
        """Runs the build job's first step with every part successful and the classes of a full pull
        request run, changed by overrides; returns (exit status, output)."""
        step = self.verify.jobs['build'].steps[0]
        environment = {name: 'success' for name in step.maps['env']}
        environment.update(DOCS_ONLY='false', DOCS_SITE_NEEDED='true', MARKETING_SITE_NEEDED='true', DOCS_QUICKSTART_NEEDED='true',
                           FRONTEND_OR_DOCS_SITE_ONLY='false', DOCS_SITE_ONLY='false', CALLED_FROM='Verify')
        environment.update(overrides)
        environment['PATH'] = '/usr/bin:/bin'
        result = subprocess.run(['bash', '-c', step.run], env=environment, capture_output=True, text=True, timeout=60)
        return result.returncode, result.stdout

    def test_givenFullRun_whenEveryPartSucceeded_thenBuildPasses(self):
        self.assertEqual(0, self._build()[0])

    def test_givenDashboardOrSiteChange_whenOnlyTheShardsWereSkipped_thenBuildPasses(self):
        # When
        status, output = self._build(FRONTEND_OR_DOCS_SITE_ONLY='true', **{shard: 'skipped' for shard in SHARD_ENV})

        # Then
        self.assertEqual(0, status, output)

    def test_givenSiteChange_whenTheShardsAndStackJobsWereSkipped_thenBuildPasses(self):
        # When
        status, output = self._build(FRONTEND_OR_DOCS_SITE_ONLY='true', DOCS_SITE_ONLY='true',
                                     **{name: 'skipped' for name in SHARD_ENV + STACK_ENV})

        # Then
        self.assertEqual(0, status, output)

    def test_givenSkipTheClassifierDidNotAllow_whenBuildRuns_thenItFails(self):
        cases = {
            'a shard skipped in a full run': dict(TEST_SHARD_2='skipped'),
            'a stack job skipped for a dashboard change': dict(FRONTEND_OR_DOCS_SITE_ONLY='true', IMAGE_TOPOLOGY='skipped',
                                                               **{shard: 'skipped' for shard in SHARD_ENV}),
            'the e2e matrix skipped without a class (classification lost)': dict(FRONTEND_OR_DOCS_SITE_ONLY='', DOCS_SITE_ONLY='',
                                                                                 FRONTEND_E2E='skipped'),
            'a shard failed for a dashboard change': dict(FRONTEND_OR_DOCS_SITE_ONLY='true', TEST_SHARD_1='failure',
                                                          TEST_SHARD_2='skipped', TEST_SHARD_3='skipped'),
            'images skipped for a site change': dict(FRONTEND_OR_DOCS_SITE_ONLY='true', DOCS_SITE_ONLY='true', IMAGES='skipped',
                                                     **{name: 'skipped' for name in SHARD_ENV + STACK_ENV}),
            'image-scans skipped for a site change': dict(FRONTEND_OR_DOCS_SITE_ONLY='true', DOCS_SITE_ONLY='true', IMAGE_SCANS='skipped',
                                                          **{name: 'skipped' for name in SHARD_ENV + STACK_ENV}),
            'a shard that ran although the class skips it': dict(FRONTEND_OR_DOCS_SITE_ONLY='true',
                                                                 TEST_SHARD_1='skipped', TEST_SHARD_2='skipped'),
            'a stack job cancelled for a site change': dict(FRONTEND_OR_DOCS_SITE_ONLY='true', DOCS_SITE_ONLY='true',
                                                            **dict({name: 'skipped' for name in SHARD_ENV + STACK_ENV},
                                                                   FRONTEND='cancelled')),
        }
        for case, overrides in cases.items():
            with self.subTest(case):
                # When
                status, output = self._build(**overrides)

                # Then
                self.assertEqual(1, status, output)
                self.assertIn('::error::', output)

    def test_givenDocumentationOnlyChange_whenTheOthersWereSkipped_thenBuildStillPasses(self):
        # Given: a Markdown-only change, which is also of both narrower classes
        skipped = ['GRADLE_DEPENDENCIES', *SHARD_ENV, 'SBOM', 'IMAGES', 'IMAGE_SMOKE', 'IMAGE_TOPOLOGY', 'IMAGE_SCANS', 'FRONTEND',
                   'FRONTEND_E2E', 'STATIC_ANALYSIS_TYPESCRIPT', 'DOCS_SITE', 'MARKETING_SITE', 'DOCS_SITE_QUICKSTART']

        # When
        status, output = self._build(DOCS_ONLY='true', DOCS_SITE_NEEDED='false', MARKETING_SITE_NEEDED='false', DOCS_QUICKSTART_NEEDED='false',
                                     FRONTEND_OR_DOCS_SITE_ONLY='true', DOCS_SITE_ONLY='true', **{name: 'skipped' for name in skipped})

        # Then
        self.assertEqual(0, status, output)

    def test_givenMarketingContentOnlyChange_whenBuildRuns_thenTheMarketingGatesAndCodeQlAreRequired(self):
        # Given: the site's copy only, so documentation-only for every other job (and of both narrower classes)
        skipped = ['GRADLE_DEPENDENCIES', *SHARD_ENV, 'SBOM', 'IMAGES', 'IMAGE_SMOKE', 'IMAGE_TOPOLOGY', 'IMAGE_SCANS', 'FRONTEND',
                   'FRONTEND_E2E', 'DOCS_SITE', 'DOCS_SITE_QUICKSTART']
        change = dict(DOCS_ONLY='true', DOCS_SITE_NEEDED='false', DOCS_QUICKSTART_NEEDED='false',
                      FRONTEND_OR_DOCS_SITE_ONLY='true', DOCS_SITE_ONLY='true', **{name: 'skipped' for name in skipped})
        cases = {'both succeeded': ({}, 0), 'the gates skipped': (dict(MARKETING_SITE='skipped'), 1),
                 'the gates failed': (dict(MARKETING_SITE='failure'), 1),
                 'CodeQL skipped': (dict(STATIC_ANALYSIS_TYPESCRIPT='skipped'), 1)}
        for case, (overrides, expected) in cases.items():
            with self.subTest(case):
                # When
                status, output = self._build(**{**change, **overrides})

                # Then
                self.assertEqual(expected, status, output)

    def test_givenReleaseRun_whenTheSiteGatesWereSkipped_thenBuildPasses(self):
        # Given: Release never runs either site's gates or the scripted quickstart (D-DD25)
        skipped = dict(DOCS_SITE='skipped', MARKETING_SITE='skipped', DOCS_SITE_QUICKSTART='skipped')

        # When
        status, output = self._build(CALLED_FROM='Release', **skipped)

        # Then
        self.assertEqual(0, status, output)


# A path to the dashboard or the site: in quotes, after a slash or after ../ (a Java string, a Kotlin
# Gradle input, a YAML value); Keycloak's frontendUrl or DEBIAN_FRONTEND do not match.
DASHBOARD_OR_SITE_PATH = re.compile(r"""(?:["'/]|\.\./)(?:frontend|docs-site)(?=["'/])""")
# docs-site/ anywhere, or docs-site as a quoted path part (ROOT / 'docs-site' / 'x' in Python).
SITE_PATH = re.compile(r"""docs-site/|(?:["'/]|\.\./)docs-site(?=["'/])""")
# Strings first, so that a // or /* inside a string (a URL, a glob such as "**/*.java") opens no
# comment; group 1 keeps every string, only the comments are dropped.
JAVA_OR_KOTLIN_COMMENT = re.compile(r'("""[\s\S]*?"""|"(?:\\.|[^"\\\n])*"|\'(?:\\.|[^\'\\\n])*\')|//[^\n]*|/\*[\s\S]*?\*/')
BINARY_SUFFIXES = ('.jar', '.p12', '.png', '.jpg', '.ico', '.woff2', '.webp', '.gz')
UNTRACKED_PARTS = {'build', '.gradle', 'out', 'node_modules', '.next'}


def _files(directory, root):
    """The files of directory: git's tracked files in a checkout, else (a test's temporary tree) every
    file outside build output and installed packages. Binary files and the verification metadata
    (checksums only) are left out."""
    if not directory.is_dir():
        return []
    listed = subprocess.run(['git', '-C', str(root), 'ls-files', '-z', '--', str(directory.relative_to(root))],
                            capture_output=True, text=True, check=False)
    if listed.returncode == 0 and listed.stdout:
        files = [root / name for name in listed.stdout.split('\0') if name]
    else:
        files = [path for path in directory.rglob('*') if not UNTRACKED_PARTS & set(path.relative_to(root).parts)]
    return sorted(path for path in files if path.is_file() and path.suffix not in BINARY_SUFFIXES
                  and path.name not in ('verification-metadata.xml',))


def _without_comments(text):
    return JAVA_OR_KOTLIN_COMMENT.sub(lambda match: match.group(1) or '', text)


def backend_reads_of_dashboard_or_site(root, minimum=200):
    """Every path to frontend/ or docs-site/ outside a Java or Kotlin comment in a file of backend/
    (sources, resources, build scripts, the Dockerfile): what the Gradle build or a backend test could
    read. frontend_or_docs_site_only skips the test shards only because there is none."""
    files = _files(root / 'backend', root)
    if len(files) < minimum:
        return [f'only {len(files)} files under backend/']
    violations = []
    for path in files:
        text = path.read_text(encoding='utf-8', errors='replace')
        if path.suffix in ('.java', '.kts'):
            text = _without_comments(text)
        violations += [f'{path.relative_to(root)}: {match.group(0)}' for match in DASHBOARD_OR_SITE_PATH.finditer(text)]
    return violations


def stack_reads_of_site(root, verify):
    """(files naming docs-site, scripts read) over what the jobs docs_site_only skips run and read: the
    repository scripts of their steps and every repository script or module those name or import
    (subdirectories of scripts/ included), the dashboard's sources, the deployment, Postman and
    configuration files and the repository root's files other than Markdown (docker-compose.yml);
    comments included, so a mention fails closed too."""
    scripts = root / 'scripts'
    pending, seen = set(), set()
    for name in STACK_JOBS:
        for step in verify.jobs[name].steps:
            pending.update(re.findall(r'(?<![\w/])(?:\.\./)?scripts/([\w./-]+[\w-])', step.run))
    while pending:
        name = pending.pop()
        if name in seen or not (scripts / name).is_file():
            continue
        seen.add(name)
        text = (scripts / name).read_text(encoding='utf-8', errors='replace')
        named = re.findall(r"""["'/]([\w./-]+\.(?:py|sh|mjs|json|sql|txt))["']""", text)
        named += [f'{module}.py' for module in re.findall(r'^\s*(?:from|import)\s+([\w]+)', text, re.M)]
        pending.update(found for found in named if (scripts / found).is_file())
    inputs = [scripts / name for name in sorted(seen)]
    for directory in ('frontend', 'deploy', 'postman', 'config'):
        inputs += _files(root / directory, root)
    inputs += [path for path in _files(root, root) if path.parent == root and path.suffix != '.md']
    violations = [str(path.relative_to(root)) for path in inputs
                  if SITE_PATH.search(path.read_text(encoding='utf-8', errors='replace'))]
    return violations, seen


def image_build_step(verify):
    return next(step for step in verify.jobs['images'].steps if 'docker build' in step.run)


def image_build_contexts(verify):
    """The build context (the last argument) of every image the images job builds."""
    commands = image_build_step(verify).run.replace('\\\n', ' ').splitlines()
    return [command.split()[-1] for command in commands if command.startswith('build ')]


SHARD_JOBS = ('test-shard-1', 'test-shard-2', 'test-shard-3')
STACK_JOBS = ('frontend', 'frontend-e2e', 'image-smoke', 'image-topology')
SHARD_ENV = ['TEST_SHARD_1', 'TEST_SHARD_2', 'TEST_SHARD_3']
STACK_ENV = ['FRONTEND', 'FRONTEND_E2E', 'IMAGE_SMOKE', 'IMAGE_TOPOLOGY']


if __name__ == '__main__':
    unittest.main()
