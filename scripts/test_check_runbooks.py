"""Tests of scripts/check-runbooks.py (remediation step R8.6)."""
import importlib.util
import tempfile
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
spec = importlib.util.spec_from_file_location('check_runbooks', ROOT / 'scripts' / 'check-runbooks.py')
checker = importlib.util.module_from_spec(spec)
spec.loader.exec_module(checker)

URL = checker.URL_PREFIX


def runbook(sections=None, sql='SELECT count(*) FROM outbox_messages;'):
    sections = checker.SECTIONS if sections is None else sections
    body = '\n\n'.join(f'## {section}\n\ntext' for section in sections)
    return f'# Title\n\n{body}\n\n```sql\n{sql}\n```\n'


def rule(url, alert='HookRelayExample'):
    annotation = f'          runbook_url: {url}\n' if url else ''
    return (f'groups:\n  - name: g\n    rules:\n      - alert: {alert}\n        expr: up == 0\n'
            f'        annotations:\n          summary: s\n{annotation}')


ALERTMANAGER = '''route:
  receiver: page
inhibit_rules:
  - source_matchers: [alertname="HookRelayExample"]
    target_matchers: [alertname=~"HookRelayExample"]
receivers:
  - name: page
'''


class CheckRunbooksTest(unittest.TestCase):
    def setUp(self):
        self.directory = tempfile.TemporaryDirectory()
        self.root = Path(self.directory.name)
        (self.root / 'docs' / 'runbooks').mkdir(parents=True)
        (self.root / 'deploy' / 'alerts').mkdir(parents=True)
        (self.root / 'deploy' / 'observability').mkdir(parents=True)
        self.names = [f'rb{number:02d}.md' for number in range(checker.CANONICAL_COUNT)]
        self.write_index(self.names)
        for name in self.names:
            self.write_runbook(name, runbook())
        self.write_rules(rule(URL + 'rb00.md#diagnosis'))
        (self.root / 'deploy' / 'observability' / 'alertmanager.yml').write_text(ALERTMANAGER)

    def tearDown(self):
        self.directory.cleanup()

    def write_index(self, names):
        rows = ''.join(f'| [`{name}`]({name}) | x |\n' for name in names)
        (self.root / 'docs' / 'runbooks' / 'README.md').write_text('# Index\n\n' + rows)

    def write_runbook(self, name, text):
        (self.root / 'docs' / 'runbooks' / name).write_text(text)

    def write_rules(self, text):
        (self.root / 'deploy' / 'alerts' / 'rules.yml').write_text(text)

    def problems(self):
        return checker.lint(self.root)

    def test_givenCompliantRunbooksAndRules_whenLinted_thenNoViolation(self):
        # When
        problems = self.problems()

        # Then
        self.assertEqual([], problems)

    def test_givenRunbookMissingVerificationSection_whenLinted_thenViolation(self):
        # Given
        self.write_runbook('rb01.md', runbook([s for s in checker.SECTIONS if s != 'Verification']))

        # When
        problems = self.problems()

        # Then
        self.assertTrue(any('rb01.md' in p and 'Verification' in p for p in problems), problems)

    def test_givenAlertRuleWithoutRunbookUrl_whenLinted_thenViolation(self):
        # Given
        self.write_rules(rule(None))

        # When
        problems = self.problems()

        # Then
        self.assertTrue(any('HookRelayExample has no runbook_url' in p for p in problems), problems)

    def test_givenRunbookUrlToMissingAnchor_whenLinted_thenViolation(self):
        # Given
        self.write_rules(rule(URL + 'rb00.md#no-such-section'))

        # When
        problems = self.problems()

        # Then
        self.assertTrue(any('missing anchor rb00.md#no-such-section' in p for p in problems), problems)

    def test_givenSqlBlockWithBindPlaceholder_whenLinted_thenViolation(self):
        for sql in ('SELECT 1 FROM deliveries WHERE id = ?;', 'SELECT 1 FROM deliveries WHERE id = :id;',
                    'SELECT 1 FROM deliveries WHERE id = $1;', "SELECT 1 FROM x WHERE a = '<fill-in>' AND b = <name>;"):
            with self.subTest(sql=sql):
                # Given
                self.write_runbook('rb02.md', runbook(sql=sql))

                # When
                problems = self.problems()

                # Then
                self.assertTrue(any('rb02.md sql block 1' in p and 'placeholder' in p for p in problems), problems)

    def test_givenLiteralsWithColonsAndCasts_whenLinted_thenNoViolation(self):
        # Given
        self.write_runbook('rb02.md', runbook(sql="SELECT now() > '2026-12-04T00:00:00Z'::timestamptz;"))

        # When
        problems = self.problems()

        # Then
        self.assertEqual([], problems)

    def test_givenSqlThatUpdatesDeliveries_whenLinted_thenViolation(self):
        # Given
        self.write_runbook('rb02.md', runbook(sql="UPDATE deliveries SET status = 'PENDING';"))

        # When
        problems = self.problems()

        # Then
        self.assertTrue(any('writes deliveries' in p for p in problems), problems)

    def test_givenUnlistedRunbookFileAndPlaceholderReceiver_whenLinted_thenViolations(self):
        # Given
        self.write_runbook('extra.md', runbook())
        (self.root / 'deploy' / 'observability' / 'alertmanager.yml').write_text(
            ALERTMANAGER.replace('name: page', 'name: placeholder') + 'x: HookRelayMissing\n')

        # When
        problems = self.problems()

        # Then
        self.assertTrue(any('extra.md' in p and 'canonical' in p for p in problems), problems)
        self.assertTrue(any('placeholder receiver' in p for p in problems), problems)
        self.assertTrue(any('unknown alert HookRelayMissing' in p for p in problems), problems)

    def test_givenCommittedRepository_whenLinted_thenNoViolation(self):
        # When
        problems = checker.lint(ROOT)

        # Then
        self.assertEqual([], problems)


if __name__ == '__main__':
    unittest.main()
