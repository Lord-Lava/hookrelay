"""Tests of two shell steps of .github/workflows/docs-deploy.yml (step DD.5 of docs/DEVELOPER_DOCS_PLAN.md).

The steps' own scripts, read from the committed workflow with the line reader of
scripts/test_ci_cache_workflows.py, run with bash and stub `gh`, `node` and `sha256sum` commands
first on PATH, so the tests need no GitHub, Node.js or network:
  - build's "Read the served versions.json ..." step: production serving no versions.json is accepted
    only while no release has a documentation artefact (security review L2);
  - attach-artefact's upload step: an absent artefact is attached, the same one is left alone, an
    erratum replaces a different one with --clobber, and a redeploy of the tag that built another one
    fails (and the asset list is read without a pipe into grep -q, review L10).
"""
import hashlib
import os
import subprocess
import tempfile
import unittest
from pathlib import Path

import test_ci_cache_workflows as reader

SHA_A = 'a' * 40
SHA_B = 'b' * 40
STUB_GH = '''#!/usr/bin/env bash
printf '%s\\n' "$*" >> "$STUB_LOG"
case "$1 $2" in
  "api "*) cat "$STUB_RELEASE_ASSETS" ;;
  "release view") cat "$STUB_TAG_ASSETS" ;;
  "release download")
    while [ "$#" -gt 0 ]; do case "$1" in --dir) dir=$2; shift ;; esac; shift; done
    cp "$STUB_ATTACHED" "$dir/" ;;
  "release upload") ;;
esac
'''
STUB_NODE = '''#!/usr/bin/env bash
printf 'node %s\\n' "$*" >> "$STUB_LOG"
'''
STUB_SHA256SUM = '''#!/usr/bin/env bash
shasum -a 256 "$@"
'''


def step_script(job, name_prefix):
    steps = reader.load('docs-deploy.yml').jobs[job].steps
    return next(step.run for step in steps if step.fields.get('name', '').startswith(name_prefix))


class DocsDeployStepsTest(unittest.TestCase):

    def setUp(self):
        self.directory = tempfile.TemporaryDirectory()
        self.root = Path(self.directory.name)
        bin_dir = self.root / 'bin'
        bin_dir.mkdir()
        for name, text in (('gh', STUB_GH), ('node', STUB_NODE), ('sha256sum', STUB_SHA256SUM)):
            (bin_dir / name).write_text(text, encoding='utf-8')
            (bin_dir / name).chmod(0o755)
        self.log = self.root / 'calls.log'
        self.environment = {
            'PATH': f'{bin_dir}{os.pathsep}{os.environ["PATH"]}', 'HOME': str(self.root), 'STUB_LOG': str(self.log),
            'STUB_RELEASE_ASSETS': str(self.root / 'release-assets.txt'), 'STUB_TAG_ASSETS': str(self.root / 'tag-assets.txt'),
            'STUB_ATTACHED': str(self.root / 'attached' / 'docs-site-v0.4.0.tar'),
            'GH_TOKEN': 'not-a-token', 'REPOSITORY': 'example/repository', 'RELEASE_TAG': 'v0.4.0',
            'RUNNER_TEMP': str(self.root / 'runner'), 'GITHUB_STEP_SUMMARY': str(self.root / 'summary.md'),
        }
        (self.root / 'runner').mkdir()
        (self.root / 'attached').mkdir()

    def tearDown(self):
        self.directory.cleanup()

    def run_step(self, script, cwd, **environment):
        result = subprocess.run(['bash', '-e', '-c', script], cwd=cwd, env=dict(self.environment, **environment),
                                capture_output=True, text=True, timeout=60)
        calls = self.log.read_text(encoding='utf-8').splitlines() if self.log.exists() else []
        return result.returncode, calls, result.stdout + result.stderr

    # ==================== BUILD: NO SERVED versions.json (review L2) ====================

    def test_givenNoServedManifest_whenAReleaseAlreadyHasAnArtefact_thenTheBuildStops(self):
        # Given: the stub node writes no served manifest; one release has its documentation artefact
        site = self.root / 'site'
        site.mkdir()
        (self.root / 'release-assets.txt').write_text('hookrelay.tar.gz\ndocs-site-v0.4.0.tar\ndocs-site-v0.4.0.tar.sha256\n')

        # When
        status, _, log = self.run_step(step_script('build', 'Read the served versions.json'), site)

        # Then
        self.assertNotEqual(0, status, log)
        self.assertIn('production serves no versions.json, but a release already has a documentation artefact', log)

    def test_givenNoServedManifestAndNoArtefactYet_whenBuilt_thenTheFirstDeploymentGoesAhead(self):
        # Given
        site = self.root / 'site'
        site.mkdir()
        (self.root / 'release-assets.txt').write_text('hookrelay.tar.gz\nsbom.cdx.json\n')

        # When
        status, calls, log = self.run_step(step_script('build', 'Read the served versions.json'), site)

        # Then
        self.assertEqual(0, status, log)
        self.assertIn('node scripts/assemble-versions.ts served --out build/served-versions.json', calls)

    # ==================== ATTACH-ARTEFACT ====================

    def attach(self, built, attached=None, docs_sha=SHA_A):
        work = self.root / 'runner' / 'docs-release'
        work.mkdir(parents=True, exist_ok=True)
        (work / 'docs-site-v0.4.0.tar').write_bytes(built)
        digest = hashlib.sha256(built).hexdigest()
        (work / 'docs-site-v0.4.0.tar.sha256').write_text(f'{digest}  docs-site-v0.4.0.tar\n')
        names = 'docs-site-v0.4.0.tar\ndocs-site-v0.4.0.tar.sha256\n' if attached is not None else 'hookrelay.tar.gz\n'
        (self.root / 'tag-assets.txt').write_text(names)
        if attached is not None:
            Path(self.environment['STUB_ATTACHED']).write_bytes(attached)
        return self.run_step(step_script('attach-artefact', 'Attach'), self.root, RELEASE_SHA256=digest, DIST_SHA256='d' * 64,
                             RELEASE_SHA=SHA_A, DOCS_SHA=docs_sha)

    def uploads(self, calls):
        return [call for call in calls if call.startswith('release upload')]

    def test_givenNoAttachedArtefact_whenAttached_thenUploadedWithoutClobber(self):
        status, calls, log = self.attach(b'tree')
        self.assertEqual(0, status, log)
        self.assertEqual(['release upload v0.4.0 docs-site-v0.4.0.tar docs-site-v0.4.0.tar.sha256 --repo example/repository'],
                         self.uploads(calls))
        self.assertIn('attached', (self.root / 'summary.md').read_text())

    def test_givenTheSameArtefactAttached_whenAttached_thenNothingUploaded(self):
        status, calls, log = self.attach(b'tree', attached=b'tree')
        self.assertEqual(0, status, log)
        self.assertEqual([], self.uploads(calls))

    def test_givenAnotherArtefactAttached_whenAnErratumAttaches_thenReplacedWithClobber(self):
        status, calls, log = self.attach(b'corrected', attached=b'tree', docs_sha=SHA_B)
        self.assertEqual(0, status, log)
        self.assertEqual(['release upload v0.4.0 docs-site-v0.4.0.tar docs-site-v0.4.0.tar.sha256 --repo example/repository --clobber'],
                         self.uploads(calls))

    def test_givenAnotherArtefactAttached_whenTheTagIsRedeployed_thenFails(self):
        status, calls, log = self.attach(b'rebuilt', attached=b'tree')
        self.assertNotEqual(0, status, log)
        self.assertIn('already has another artefact', log)
        self.assertEqual([], self.uploads(calls))


if __name__ == '__main__':
    unittest.main()
