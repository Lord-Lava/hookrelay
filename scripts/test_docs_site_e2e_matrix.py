#!/usr/bin/env python3
"""Structure tests of the docs-site-e2e matrix of .github/workflows/docs-site-gates.yml.

The job runs its checks in parallel legs on the docs-site job's build: one Playwright leg per project
of docs-site/playwright.config.ts and one Lighthouse leg. Together the legs must run exactly what
the single job ran (every project's suite and Lighthouse, Lighthouse whatever the suite's outcome),
and no leg's artifact may overwrite another's. Standard library only.
"""
import re
import unittest
from pathlib import Path

import test_ci_cache_workflows as reader

ROOT = Path(__file__).resolve().parent.parent
CONFIG = ROOT / 'docs-site' / 'playwright.config.ts'


def matrix_values(job, key):
    """The items of a block-sequence matrix key (key:, then '- item' lines) of a job."""
    lines = job.lines
    start = lines.index(f'        {key}:')
    values = []
    for line in lines[start + 1:]:
        match = re.fullmatch(r'          - ([A-Za-z0-9_.-]+)', line)
        if not match:
            break
        values.append(match.group(1))
    return values


class DocsSiteE2eMatrixTest(unittest.TestCase):

    def setUp(self):
        self.job = reader.load('docs-site-gates.yml').jobs['docs-site-e2e']
        self.projects = re.findall(r"\{ name: '([a-z]+)'", CONFIG.read_text(encoding='utf-8'))

    # ==================== LEGS ====================

    def test_givenGatesWorkflow_whenMatrixRead_thenOneLegPerPlaywrightProjectAndOneForLighthouse(self):
        # When
        legs = matrix_values(self.job, 'check')

        # Then
        self.assertEqual(['chromium', 'firefox'], self.projects)
        self.assertEqual(self.projects + ['lighthouse'], legs)
        self.assertIn('      fail-fast: false', self.job.lines)
        self.assertEqual(['docs-site'], self.job.needs)

    def test_givenPlaywrightStep_whenRead_thenEachBrowserLegRunsItsOwnProjectOnly(self):
        # When
        steps = [step for step in self.job.steps if 'e2e-in-container.sh' in step.run]

        # Then
        self.assertEqual(1, len(steps))
        self.assertEqual('scripts/e2e-in-container.sh --project "$PROJECT"', steps[0].run)
        self.assertEqual({'PROJECT': '${{ matrix.check }}'}, steps[0].maps['env'])
        self.assertEqual("matrix.check != 'lighthouse'", steps[0].condition)

    def test_givenLighthouseStep_whenRead_thenItRunsInItsOwnLegWhateverTheSuiteDid(self):
        # When
        steps = [step for step in self.job.steps if 'lighthouse-in-container.sh' in step.run]

        # Then: the only condition is the leg, so neither a failed nor a skipped suite stops it
        self.assertEqual(1, len(steps))
        self.assertEqual("matrix.check == 'lighthouse'", steps[0].condition)

    def test_givenUploadStep_whenRead_thenEveryLegUploadsUnderItsOwnName(self):
        # When
        uploads = [step for step in self.job.steps if step.uses.startswith('actions/upload-artifact@')]

        # Then
        self.assertEqual(1, len(uploads))
        self.assertEqual('docs-site-e2e-${{ matrix.check }}', uploads[0].maps['with']['name'])
        self.assertEqual('always()', uploads[0].condition)


if __name__ == '__main__':
    unittest.main()
