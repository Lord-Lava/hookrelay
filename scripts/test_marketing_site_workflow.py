"""Structural tests of the marketing site's CI wiring (step MW.2 of the marketing website plan, Section
12.5; PR #134 review L8).

The marketing-site gates must stay a reusable workflow with read-only permissions and no secrets,
Verify must call it outside Release only and without secrets, the required build job must require
it, and every full run must set marketing_site=true. Each rule is a function over the workflow text
(standard library only, as scripts/test_docs_deploy_isolation.py reads workflows), checked on the
committed files and on a violating mutation of them.
"""
import re
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
GATES = ROOT / '.github' / 'workflows' / 'marketing-site-gates.yml'
VERIFY = ROOT / '.github' / 'workflows' / 'verify.yml'
PINNED = re.compile(r'^\s*(?:-\s+)?uses:\s+(?!\./)([^@\s]+)@([0-9a-f]{40})\b', re.M)
USES = re.compile(r'^\s*(?:-\s+)?uses:\s+(?!\./)(\S+)', re.M)


def job_block(text, name):
    """The lines of one job of a workflow (two-space indented key under jobs:)."""
    match = re.search(rf'^  {re.escape(name)}:\n((?:(?:    |\n).*\n?)*)', text, re.M)
    return match.group(1) if match else ''


def gates_problems(text):
    problems = []
    trigger = re.search(r'^on:\n((?:  .*\n)+)', text, re.M)
    if not trigger or trigger.group(1).strip() != 'workflow_call:':
        problems.append('on: must be exactly workflow_call')
    if not re.search(r'^permissions:\n  contents: read\n', text, re.M):
        problems.append('top-level permissions must be contents: read')
    if re.search(r'\bsecrets\.|\$\{\{\s*secrets', text):
        problems.append('no secret may be read')
    if re.search(r'^\s*permissions:\n(?:\s+\w+: \w+\n)*\s+\w+: write', text, re.M):
        problems.append('no write permission')
    for match in USES.finditer(text):
        if not PINNED.match(match.group(0)):
            problems.append(f'action not pinned by a full commit SHA: {match.group(1)}')
    return problems


def verify_problems(text):
    problems = []
    job = job_block(text, 'marketing-site')
    if 'uses: ./.github/workflows/marketing-site-gates.yml' not in job:
        problems.append('Verify must call marketing-site-gates.yml from job marketing-site')
    condition = re.search(r'^    if: (.*)$', job, re.M)
    if not condition or "github.workflow != 'Release'" not in condition.group(1) \
            or "needs.changes.outputs.marketing_site == 'true'" not in condition.group(1):
        problems.append("the call must be skipped under Release and when marketing_site is false")
    if re.search(r'^    secrets:', job, re.M):
        problems.append('the call must pass no secrets')
    build = job_block(text, 'build')
    needs = re.search(r'^    needs: \[([^\]]*)\]', build, re.M)
    if not needs or 'marketing-site' not in [part.strip() for part in needs.group(1).split(',')]:
        problems.append('build must need marketing-site')
    if '"marketing-site $MARKETING_SITE $marketing_site"' not in build:
        problems.append('build must check the marketing-site result')
    changes = job_block(text, 'changes')
    if 'marketing_site: ${{ steps.classify.outputs.marketing_site }}' not in changes:
        problems.append('changes must output marketing_site')
    every_job = re.search(r'every_job\(\) \{\n((?:.*\n)*?)\s*\}', changes)
    if not every_job or "printf 'marketing_site=true\\n'" not in every_job.group(1):
        problems.append('a full run must set marketing_site=true')
    return problems


class MarketingSiteWorkflowTest(unittest.TestCase):

    def setUp(self):
        self.gates = GATES.read_text(encoding='utf-8')
        self.verify = VERIFY.read_text(encoding='utf-8')

    # ==================== COMMITTED WORKFLOW TESTS ====================

    def test_givenCommittedGatesWorkflow_whenChecked_thenReusableReadOnlyWithoutSecrets(self):
        self.assertEqual([], gates_problems(self.gates))

    def test_givenCommittedVerifyWorkflow_whenChecked_thenItCallsAndRequiresTheMarketingGates(self):
        self.assertEqual([], verify_problems(self.verify))

    # ==================== VIOLATION TESTS ====================

    def test_givenGatesMutations_whenChecked_thenEachIsRefused(self):
        mutations = {
            'a pull_request trigger': self.gates.replace('on:\n  workflow_call:\n', 'on:\n  workflow_call:\n  pull_request:\n'),
            'write permission': self.gates.replace('permissions:\n  contents: read\n', 'permissions:\n  contents: write\n', 1),
            'a secret': self.gates + '      - run: echo "${{ secrets.TOKEN }}"\n',
            'an unpinned action': self.gates + '      - uses: actions/checkout@v7\n',
        }
        for case, text in mutations.items():
            with self.subTest(case):
                self.assertNotEqual([], gates_problems(text))

    def test_givenVerifyMutations_whenChecked_thenEachIsRefused(self):
        mutations = {
            'no Release skip': self.verify.replace("github.workflow != 'Release' && needs.changes.outputs.marketing_site == 'true'",
                                                   "needs.changes.outputs.marketing_site == 'true'"),
            'secrets passed': self.verify.replace('    uses: ./.github/workflows/marketing-site-gates.yml\n',
                                                  '    uses: ./.github/workflows/marketing-site-gates.yml\n    secrets: inherit\n'),
            'not required by build': self.verify.replace('docs-site, marketing-site, docs-site-quickstart]', 'docs-site, docs-site-quickstart]'),
            'full run without marketing_site': self.verify.replace("            printf 'marketing_site=true\\n' >> \"$GITHUB_OUTPUT\"\n", ''),
        }
        for case, text in mutations.items():
            with self.subTest(case):
                self.assertNotEqual(text, self.verify, case)
                self.assertNotEqual([], verify_problems(text))


if __name__ == '__main__':
    unittest.main()
