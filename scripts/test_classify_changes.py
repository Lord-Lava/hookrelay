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
            self.assertEqual('earlier=1\ndocs_only=true\n', output_file.read_text())
            self.assertTrue(stdout.getvalue().endswith('docs_only=true\n'))


if __name__ == '__main__':
    unittest.main()
