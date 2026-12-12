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

    def test_givenDocsSitePage_whenScanned_thenPlaceholderRulesApplyAndSiteRoutesAreNotRepositoryLinks(self):
        # Given: an MDX page of the documentation site with a site-route link, a fragment link and residue
        text = ('---\ntitle: Page\n---\n\nSee [the quickstart](/quickstart/) and [receivers](/guides/x/#receivers).\n'
                'TODO finish\nHello {{ name }}\n')

        # When
        findings = self.scan(text, relative='docs-site/src/content/docs/page.mdx')

        # Then: the residue is reported, the site routes are left to scripts/check-docs-site-links.py
        self.assertEqual([('docs-site/src/content/docs/page.mdx', 6, 'todo-marker'),
                          ('docs-site/src/content/docs/page.mdx', 7, 'mustache')], findings)

    def test_givenDocsSiteReadme_whenScanned_thenInScopeWithLinks(self):
        # When
        findings = self.scan('See [the guide](missing.md).\n', relative='docs-site/README.md')

        # Then
        self.assertEqual([('docs-site/README.md', 1, 'broken-link')], findings)

    # ==================== RELATIVE LINK TESTS ====================

    def test_given_broken_relative_link_when_linting_then_fails(self):
        for target in ('missing.md', '../docs/missing.md#section', 'img/absent.png'):
            with self.subTest(target=target):
                # Given
                text = f'See [the record]({target}) and ![a figure]({target}).\n'

                # When
                findings = self.scan(text)

                # Then
                self.assertEqual(
                    [('docs/record.md', 1, 'broken-link'), ('docs/record.md', 1, 'broken-link')],
                    findings)

    def test_given_broken_reference_definition_when_linting_then_fails(self):
        # Given
        text = 'See [the policy][policy].\n\n[policy]: VERIFICATION_POLICY.md "Policy"\n'

        # When
        findings = self.scan(text)

        # Then
        self.assertEqual([('docs/record.md', 3, 'broken-link')], findings)

    def test_given_resolvable_relative_links_when_linting_then_not_reported(self):
        # Given
        (self.root / 'docs' / 'runbooks').mkdir(parents=True)
        (self.root / 'docs' / 'runbooks' / 'README.md').write_text('Runbooks\n', encoding='utf-8')
        (self.root / 'postman').mkdir()
        (self.root / 'postman' / 'HookRelay%20API.json').write_text('{}\n', encoding='utf-8')
        (self.root / 'AGENTS.md').write_text('Rules\n', encoding='utf-8')
        text = ('[runbooks](runbooks/README.md#conventions), [rules](../AGENTS.md), '
                '[root](/AGENTS.md), [collection](../postman/HookRelay%20API.json), '
                '[folder](runbooks/), [anchor](#top) and <[angle](<../AGENTS.md>)>.\n')

        # When
        findings = self.scan(text)

        # Then
        self.assertEqual([], findings)

    def test_given_external_code_and_commented_links_when_linting_then_ignored(self):
        # Given
        text = ('[site](https://example.com/missing.md), [mail](mailto:ops@example.com), '
                '`[code](missing.md)`\n<!-- [hidden](missing.md) -->\n'
                '```\n[fenced](missing.md)\n```\n')

        # When
        findings = self.scan(text)

        # Then
        self.assertEqual([], findings)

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
