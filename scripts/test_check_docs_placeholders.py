"""Unit tests for scripts/check-docs-placeholders.py (audit finding M-28)."""
import contextlib
import importlib.util
import io
import tempfile
import unittest
from pathlib import Path

spec = importlib.util.spec_from_file_location(
    'docs_placeholders', Path(__file__).with_name('check-docs-placeholders.py'))
placeholders = importlib.util.module_from_spec(spec)
spec.loader.exec_module(placeholders)


class CheckDocsPlaceholdersTest(unittest.TestCase):

    def setUp(self):
        self.directory = tempfile.TemporaryDirectory()
        self.root = Path(self.directory.name)

    def tearDown(self):
        self.directory.cleanup()

    def scan(self, text, relative='docs/record.md'):
        path = self.root / relative
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text(text, encoding='utf-8')
        _, findings = placeholders.scan(self.root)
        return [(path, line, rule) for path, line, rule, _ in findings]

    # ==================== RULE TESTS ====================

    def test_given_standalone_upper_snake_line_when_scanned_then_reported(self):
        # Given
        text = '## Verification\n\nVERIFICATION_RESULTS\n'

        # When
        findings = self.scan(text)

        # Then
        self.assertEqual([('docs/record.md', 3, 'template-token')], findings)

    def test_given_home_path_when_scanned_then_reported(self):
        for path in ('/home/alice/projects/hookrelay', '/Users/alice/work'):
            with self.subTest(path=path):
                # Given
                text = f'Work moved to `{path}` before verification.\n'

                # When
                findings = self.scan(text)

                # Then
                self.assertEqual([('docs/record.md', 1, 'workstation-path')], findings)

    def test_given_todo_word_when_scanned_then_reported(self):
        for marker in ('TODO', 'TBD', 'FIXME', 'XXX'):
            with self.subTest(marker=marker):
                # Given
                text = f'Retry limits: {marker} confirm with the maintainer.\n'

                # When
                findings = self.scan(text)

                # Then
                self.assertEqual([('docs/record.md', 1, 'todo-marker')], findings)

    def test_given_mustache_and_lorem_ipsum_when_scanned_then_both_reported(self):
        # Given
        text = 'Endpoint: {{endpoint_url}}\nLorem ipsum dolor sit amet.\n'

        # When
        findings = self.scan(text, relative='README.md')

        # Then
        self.assertEqual([('README.md', 1, 'mustache'), ('README.md', 2, 'lorem-ipsum')], findings)

    # ==================== EXCLUSION TESTS ====================

    def test_given_token_inside_code_fence_when_scanned_then_ignored(self):
        for fence in ('```', '~~~', '  ````'):
            with self.subTest(fence=fence):
                # Given
                text = f'States:\n\n{fence}text\nPENDING\nIN_PROGRESS\n{fence.strip()}\n'

                # When
                findings = self.scan(text)

                # Then
                self.assertEqual([], findings)

    def test_given_inline_mention_when_scanned_then_ignored(self):
        # Given
        text = ('The record ended with the literal token `VERIFICATION_RESULTS` and a\n'
                'TODOLIST heading; `PENDING` is a status. Visit https://example.com/home/a/b.\n')

        # When
        findings = self.scan(text)

        # Then
        self.assertEqual([], findings)

    def test_given_allow_comment_when_scanned_then_ignored(self):
        # Given
        text = 'Example path /home/alice/x/ <!-- docs-lint: allow -->\n'

        # When
        findings = self.scan(text)

        # Then
        self.assertEqual([], findings)

    def test_given_html_comment_spanning_lines_when_scanned_then_ignored(self):
        # Given
        text = 'Intro <!-- review-tool marker\nTODO from the tool\nSUMMARY_TOKEN\n-->\nDone.\n'

        # When
        findings = self.scan(text)

        # Then
        self.assertEqual([], findings)

    def test_given_file_outside_scope_when_scanned_then_ignored(self):
        # Given
        text = 'TODO\n'

        # When
        findings = self.scan(text, relative='backend/README.md')

        # Then
        self.assertEqual([], findings)

    def test_given_frozen_master_plan_when_scanned_then_only_exempted_rules_skipped(self):
        # Given
        text = 'Repository: /Users/alice/hookrelay\nUse {{base_url}}; no TODO.\nPLAN_TOKEN\n'

        # When
        findings = self.scan(text, relative='docs/PRODUCTION_REMEDIATION_MASTER_PLAN.md')

        # Then
        self.assertEqual(
            [('docs/PRODUCTION_REMEDIATION_MASTER_PLAN.md', 3, 'template-token')], findings)

    # ==================== COMMAND-LINE TESTS ====================

    def test_given_finding_when_main_runs_then_prints_file_line_rule_and_exits_one(self):
        # Given
        record = self.root / 'docs' / 'record.md'
        record.parent.mkdir(parents=True)
        record.write_text('Intro\nRESULTS_TOKEN\n', encoding='utf-8')
        output = io.StringIO()

        # When
        with contextlib.redirect_stdout(output), contextlib.redirect_stderr(io.StringIO()):
            status = placeholders.main(['--root', str(self.root)])

        # Then
        self.assertEqual(1, status)
        self.assertEqual('docs/record.md:2: template-token: RESULTS_TOKEN\n', output.getvalue())

    def test_given_clean_paths_override_when_main_runs_then_exits_zero(self):
        # Given
        (self.root / 'docs').mkdir()
        (self.root / 'docs' / 'dirty.md').write_text('TODO\n', encoding='utf-8')
        (self.root / 'notes.md').write_text('All verification commands ran.\n', encoding='utf-8')

        # When
        with contextlib.redirect_stdout(io.StringIO()), contextlib.redirect_stderr(io.StringIO()):
            status = placeholders.main(['--root', str(self.root), '--paths', 'notes.md'])

        # Then
        self.assertEqual(0, status)


if __name__ == '__main__':
    unittest.main()
