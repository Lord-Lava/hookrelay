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
            self.assertEqual('earlier=1\ndocs_site=false\ndocs_quickstart=false\ndocs_only=true\n', output_file.read_text())
            self.assertTrue(stdout.getvalue().endswith('docs_site=false\ndocs_quickstart=false\ndocs_only=true\n'))

    def test_givenPushToMain_whenMainRuns_thenEveryJobAndTheQuickstartOnlyForItsInputs(self):
        for paths, quickstart in (('docs/testing.md\n', 'false'), ('docs-site/samples/go/requests/send_event.go\n', 'true')):
            with self.subTest(paths.strip()), tempfile.TemporaryDirectory() as tmp:
                # Given: what a push's head commit changed
                output_file = Path(tmp) / 'github-output'
                stdin, stdout = sys.stdin, io.StringIO()
                sys.stdin = io.StringIO(paths)
                try:
                    # When
                    with contextlib.redirect_stdout(stdout):
                        status = classify_changes.main(['--push', '--output', str(output_file)])
                finally:
                    sys.stdin = stdin

                # Then: a push runs every job; only the scripted quickstart depends on the paths
                self.assertEqual(0, status)
                self.assertEqual(f'docs_site=true\ndocs_quickstart={quickstart}\ndocs_only=false\n', output_file.read_text())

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

    # ==================== SCRIPTED QUICKSTART TESTS ====================

    def test_givenQuickstartSampleContractOrRunChange_whenClassified_thenScriptedQuickstartRuns(self):
        # Given: the quickstart page, a sample, the contract, the code that turns them into the run's
        # commands and statuses, the run itself, a helper it imports, and the job's workflow
        paths = ('docs-site/src/content/docs/quickstart.mdx', 'docs-site/samples/java/requests/SendEvent.java',
                 'docs-site/samples/shell/verify.sh', 'docs/openapi.yaml', 'docs-site/src/reference/model.ts',
                 'docs-site/src/brand.ts', 'docs-site/scripts/lib/quickstart.ts', 'docs-site/scripts/run-samples.ts',
                 'docs-site/e2e-quickstart/quickstart.spec.ts', 'docs-site/playwright.quickstart.config.ts',
                 'docs-site/package-lock.json', 'scripts/verify-docs-quickstart.py', 'scripts/verify-dashboard-e2e.py',
                 'scripts/smoke-receiver.py', '.github/workflows/verify.yml')
        for path in paths:
            with self.subTest(path):
                # When / Then
                self.assertTrue(classify_changes.docs_quickstart_needed([path]))

    def test_givenEveryQuickstartInput_whenLookedUp_thenItExists(self):
        for entry in classify_changes.QUICKSTART_INPUTS:
            with self.subTest(entry):
                self.assertTrue((ROOT / entry).exists())

    def test_givenOtherPageGuideOrCode_whenClassified_thenNoScriptedQuickstart(self):
        for paths in (['docs-site/src/content/docs/index.mdx'], ['docs/testing.md', 'README.md'],
                      ['backend/src/main/java/com/hookrelay/event/EventController.java'], ['frontend/src/app/page.tsx'],
                      ['docs-site/samples-extra/x.md'], []):
            with self.subTest(paths):
                # When / Then
                self.assertFalse(classify_changes.docs_quickstart_needed(paths))


if __name__ == '__main__':
    unittest.main()
