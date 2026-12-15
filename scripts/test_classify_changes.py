"""Unit tests for scripts/classify-changes.py, the docs-only path filter of the Verify workflow."""
import contextlib
import importlib.util
import io
import re
import sys
import tempfile
import unittest
from pathlib import Path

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
            self.assertEqual('earlier=1\ndocs_site=false\nmarketing_site=false\ndocs_quickstart=false\ndocs_only=true\n',
                             output_file.read_text())
            self.assertTrue(stdout.getvalue().endswith('docs_site=false\nmarketing_site=false\ndocs_quickstart=false\ndocs_only=true\n'))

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
                     'docs-site/package-lock.json', 'docs-site/scripts/lib/internal-references.ts', 'frontend/scripts/audit-gate.mjs',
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
            if entry == 'brand/':
                continue  # MW.1 creates the brand registry.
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

if __name__ == '__main__':
    unittest.main()
