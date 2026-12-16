"""Unit tests for scripts/check-docs-site-links.py (step DD.1 of docs/DEVELOPER_DOCS_PLAN.md, Section 6.6)."""
import importlib.util
import tempfile
import unittest
from pathlib import Path

spec = importlib.util.spec_from_file_location('check_docs_site_links', Path(__file__).with_name('check-docs-site-links.py'))
links = importlib.util.module_from_spec(spec)
spec.loader.exec_module(links)

ORIGIN = 'https://docs.example.org'


def page(route, body):
    return (f'<html><head><link rel="canonical" href="{ORIGIN}{route}"><link rel="stylesheet" href="/_astro/a.css">'
            f'</head><body>{body}</body></html>')


class CheckDocsSiteLinksTest(unittest.TestCase):

    def setUp(self):
        self.directory = tempfile.TemporaryDirectory()
        self.dist = Path(self.directory.name)
        self.files = {
            'index.html': page('/', '<a href="/guide/#steps">Guide</a><a href="#top-id" id="top-id">Top</a>'
                                    '<a href="https://www.example.com/x">External</a>'),
            'guide/index.html': page('/guide/', '<h2 id="steps">Steps</h2><a href="../">Home</a>'
                                               f'<a href="{ORIGIN}/guide/#steps">Self</a>'),
            '_astro/a.css': 'p{}',
        }

    def tearDown(self):
        self.directory.cleanup()

    def problems(self):
        for relative, text in self.files.items():
            path = self.dist / relative
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_text(text, encoding='utf-8')
        return links.check(self.dist)[0]

    # ==================== PASSING FIXTURE ====================

    def test_givenResolvableLinksAndFragments_whenChecked_thenNoProblem(self):
        self.assertEqual([], self.problems())

    # ==================== BROKEN LINKS ====================

    def test_givenLinkToMissingRoute_whenChecked_thenProblem(self):
        self.files['index.html'] = page('/', '<a href="/missing/">Missing</a>')
        self.assertEqual(['index.html: /missing/: no built file for /missing/'], self.problems())

    def test_givenLinkToMissingFragment_whenChecked_thenProblem(self):
        self.files['index.html'] = page('/', '<a href="/guide/#nowhere">Guide</a>')
        problems = self.problems()
        self.assertEqual(1, len(problems))
        self.assertIn('has no element with id "nowhere"', problems[0])

    def test_givenMissingAssetOrSameOriginAbsoluteLink_whenChecked_thenProblems(self):
        self.files['index.html'] = page('/', f'<script src="/_astro/gone.js"></script><a href="{ORIGIN}/gone/">x</a>')
        problems = self.problems()
        self.assertEqual(2, len(problems), problems)

    def test_givenCanonicalNamingAnotherPage_whenChecked_thenProblem(self):
        self.files['guide/index.html'] = page('/other/', '<h2 id="steps">Steps</h2>')
        self.assertTrue(any('does not name the page /guide/' in problem for problem in self.problems()))

    def test_givenArchivedCopyWhoseCanonicalNamesTheLatestPage_whenChecked_thenNoProblem(self):
        # An archived copy of an earlier release under /v0.3/ (step DD.4) points its canonical links at
        # the same page of the latest documentation; it may link to the latest root by absolute URL.
        self.files['v0.3/guide/index.html'] = page('/guide/', f'<h2 id="steps">Steps</h2><a href="/v0.3/guide/#steps">Self</a>'
                                                           f'<a href="{ORIGIN}/">Latest</a>')
        self.assertEqual([], self.problems())

    def test_givenArchivedCopyWhoseCanonicalNamesAnotherPage_whenChecked_thenProblem(self):
        self.files['v0.3/guide/index.html'] = page('/other/', '<h2 id="steps">Steps</h2>')
        self.files['guide2/index.html'] = page('/v0.3/guide2/', '')
        problems = self.problems()
        self.assertTrue(any('v0.3/guide/index.html: canonical link' in problem for problem in problems), problems)
        self.assertTrue(any('guide2/index.html: canonical link' in problem for problem in problems), problems)

    # ==================== LLMS.TXT ====================

    def test_givenLlmsTxtListingBuiltPages_whenChecked_thenNoProblem(self):
        # The index an indexable build publishes (docs-site/scripts/llms-txt.ts, decision MW-Q30).
        self.files['llms.txt'] = f'# Docs\n\n> Summary.\n\n## Pages\n\n- [Home]({ORIGIN}/): x\n- [Guide]({ORIGIN}/guide/#steps): y\n'
        self.assertEqual([], self.problems())

    def test_givenLlmsTxtListingAMissingPageOrFragment_whenChecked_thenProblems(self):
        self.files['llms.txt'] = f'# Docs\n\n> Summary.\n\n## Pages\n\n- [Gone]({ORIGIN}/gone/): x\n- [Guide]({ORIGIN}/guide/#nowhere)\n'
        self.assertEqual([f'llms.txt: {ORIGIN}/gone/: no built file for /gone/',
                          f'llms.txt: {ORIGIN}/guide/#nowhere: guide/index.html has no element with id "nowhere"'], self.problems())

    def test_givenLlmsTxtListingAnotherOriginOrARelativeLink_whenChecked_thenProblems(self):
        self.files['llms.txt'] = '# Docs\n\n> Summary.\n\n## Pages\n\n- [Staging](https://staging.example.org/guide/)\n- [Relative](guide/)\n'
        self.assertEqual(['llms.txt: https://staging.example.org/guide/: not on the site origin https://docs.example.org',
                          f'llms.txt: guide/: not on the site origin https://docs.example.org'], self.problems())

    def test_givenMissingDistDirectory_whenMainRuns_thenFails(self):
        self.assertEqual(1, links.main(['--dist', str(self.dist / 'absent')]))


if __name__ == '__main__':
    unittest.main()
