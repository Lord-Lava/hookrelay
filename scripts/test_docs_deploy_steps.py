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
import json
import io
import os
import subprocess
import tarfile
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
exit "${STUB_NODE_STATUS:-0}"
'''
# A stub curl for the first deploy's Cloudflare API check: it logs its arguments (never the header
# file's content), records the Authorization header it was given, then answers the project or the
# deployments request from the fixture files with the fixture status, or fails like a network error.
STUB_CURL = '''#!/usr/bin/env bash
printf 'curl %s\\n' "$*" >> "$STUB_LOG"
url=${@: -1}
while [ "$#" -gt 0 ]; do
  case "$1" in
    --header) case "$2" in @*) cat "${2#@}" >> "$STUB_HEADERS" ;; *) printf '%s\\n' "$2" >> "$STUB_HEADERS" ;; esac; shift ;;
    --output) out=$2; shift ;;
  esac
  shift
done
case "$url" in
  */deployments) kind=DEPLOYMENTS ;;
  */pages/projects/*) kind=PROJECT ;;
  *) exit 3 ;;
esac
status_var="STUB_CF_${kind}_STATUS"; body_var="STUB_CF_${kind}"
[ "${!status_var:-200}" = network ] && exit 7
cp "${!body_var}" "$out"
printf '%s' "${!status_var:-200}"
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
        for name, text in (('gh', STUB_GH), ('node', STUB_NODE), ('sha256sum', STUB_SHA256SUM), ('curl', STUB_CURL)):
            (bin_dir / name).write_text(text, encoding='utf-8')
            (bin_dir / name).chmod(0o755)
        self.log = self.root / 'calls.log'
        self.environment = {
            'PATH': f'{bin_dir}{os.pathsep}{os.environ["PATH"]}', 'HOME': str(self.root), 'STUB_LOG': str(self.log),
            'STUB_RELEASE_ASSETS': str(self.root / 'release-assets.txt'), 'STUB_TAG_ASSETS': str(self.root / 'tag-assets.txt'),
            'STUB_ATTACHED': str(self.root / 'attached' / 'docs-site-v0.4.0.tar'),
            'GH_TOKEN': 'not-a-token', 'REPOSITORY': 'example/repository', 'RELEASE_TAG': 'v0.4.0',
            'RUNNER_TEMP': str(self.root / 'runner'), 'GITHUB_STEP_SUMMARY': str(self.root / 'summary.md'),
            'FIRST_DEPLOY': 'false', 'STUB_HEADERS': str(self.root / 'headers.txt'),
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

    def test_givenServedManifestReadFailing_whenBuiltNormally_thenTheBuildStops(self):
        # Given: the served-manifest read fails (assemble-versions.ts refuses every answer but 200, the
        # docs host redirect and 404, such as pages.dev's 522 of run 49527738114)
        site = self.root / 'site'
        site.mkdir()
        (self.root / 'release-assets.txt').write_text('hookrelay.tar.gz\n')

        # When
        status, calls, log = self.run_step(step_script('build', 'Read the served versions.json'), site, STUB_NODE_STATUS='1')

        # Then
        self.assertNotEqual(0, status, log)
        self.assertIn('node scripts/assemble-versions.ts served --out build/served-versions.json', calls)
        self.assertFalse([call for call in calls if call.startswith('release download')], calls)

    def test_givenFirstDeploy_whenBuilt_thenThePublicOriginIsNotReadAndNoOlderVersionIsKept(self):
        # Given: no release has a documentation artefact yet
        site = self.root / 'site'
        site.mkdir()
        (self.root / 'release-assets.txt').write_text('hookrelay.tar.gz\nsbom.cdx.json\n')

        # When
        status, calls, log = self.run_step(step_script('build', 'Read the served versions.json'), site, FIRST_DEPLOY='true')

        # Then: assemble-versions.ts is never run (no request to the public origin) and no manifest exists
        self.assertEqual(0, status, log)
        self.assertFalse([call for call in calls if call.startswith('node')], calls)
        self.assertFalse((site / 'build' / 'served-versions.json').exists())

    def test_givenFirstDeployWhenAReleaseAlreadyHasAnArtefact_whenBuilt_thenTheBuildStops(self):
        # Given: a documentation artefact is attached, so a deployment already happened
        site = self.root / 'site'
        site.mkdir()
        (self.root / 'release-assets.txt').write_text('docs-site-v0.4.0.tar\n')

        # When
        status, _, log = self.run_step(step_script('build', 'Read the served versions.json'), site, FIRST_DEPLOY='true')

        # Then
        self.assertNotEqual(0, status, log)
        self.assertIn('a release already has a documentation artefact', log)

    # ==================== THE FIRST DEPLOY'S CLOUDFLARE API CHECK ====================

    ACCOUNT = '0123456789abcdef0123456789abcdef'
    TOKEN = 'stub-token-value-for-tests'
    PROJECT = 'docs-project'

    def project(self, **change):
        result = {'id': 'project-id', 'name': self.PROJECT, 'production_branch': 'main', 'canonical_deployment': None,
                  'latest_deployment': None, 'subdomain': f'{self.PROJECT}.pages.dev', **change}
        return {'success': True, 'errors': [], 'messages': [], 'result': result}

    def deployments(self, *environments, total=None, **change):
        items = [{'id': f'deployment-{index}', 'project_name': self.PROJECT, 'environment': environment}
                 for index, environment in enumerate(environments)]
        info = {'page': 1, 'per_page': 25, 'count': len(items), 'total_count': len(items) if total is None else total}
        return {'success': True, 'errors': [], 'messages': [], 'result': items, 'result_info': info, **change}

    def api_check(self, job='deploy-production', project=None, deployments=None, **environment):
        files = {}
        for kind, body in (('PROJECT', self.project() if project is None else project),
                           ('DEPLOYMENTS', self.deployments() if deployments is None else deployments)):
            path = self.root / f'{kind.lower()}.json'
            path.write_text(body if isinstance(body, str) else json.dumps(body), encoding='utf-8')
            files[f'STUB_CF_{kind}'] = str(path)
        variables = dict(files, CLOUDFLARE_API_TOKEN=self.TOKEN, CLOUDFLARE_ACCOUNT_ID=self.ACCOUNT,
                         CLOUDFLARE_PAGES_PROJECT=self.PROJECT)
        variables.update(environment)
        status, calls, log = self.run_step(step_script(job, 'First deploy only'), self.root, **variables)
        # Never the token or the account ID in the output, never the token on a command line
        self.assertNotIn(self.TOKEN, log)
        self.assertNotIn(self.ACCOUNT, log)
        self.assertFalse([call for call in calls if self.TOKEN in call], calls)
        return status, calls, log

    def test_givenEmptyOrPreviewOnlyProject_whenChecked_thenTheFirstDeployGoesAheadInBothDeployJobs(self):
        for job in ('deploy-preview', 'deploy-production'):
            for environments in ((), ('preview',), ('preview', 'preview')):
                with self.subTest(job=job, environments=environments):
                    # When
                    status, calls, log = self.api_check(job, deployments=self.deployments(*environments))

                    # Then: two authenticated GETs of the configured account's project, over HTTPS only
                    self.assertEqual(0, status, log)
                    self.assertIn('has no production deployment', log)
                    urls = [call.split()[-1] for call in calls if call.startswith('curl')]
                    base = f'https://api.cloudflare.com/client/v4/accounts/{self.ACCOUNT}/pages/projects/{self.PROJECT}'
                    self.assertEqual([base, f'{base}/deployments'], urls[-2:])
                    self.assertFalse([call for call in calls if call.startswith('curl') and not call.startswith('curl --disable ')], calls)
                    self.assertIn(f'Authorization: Bearer {self.TOKEN}', Path(self.environment['STUB_HEADERS']).read_text())

    def test_givenProjectWithAProductionDeployment_whenChecked_thenRefused(self):
        # Given: a production deployment among preview ones, or a project that names one
        cases = {
            'the project already has 1 production deployment(s)': {'deployments': self.deployments('preview', 'production')},
            'and no production deployment': {'project': self.project(canonical_deployment={'id': 'x', 'environment': 'production'})},
        }
        for expected, change in cases.items():
            with self.subTest(expected):
                status, _, log = self.api_check(**change)
                self.assertNotEqual(0, status, log)
                self.assertIn(expected, log)

    def test_givenApiFailure_whenChecked_thenRefused(self):
        cases = {
            'answered HTTP 500 to the project request': {'STUB_CF_PROJECT_STATUS': '500'},
            'answered HTTP 429 to the deployments request': {'STUB_CF_DEPLOYMENTS_STATUS': '429'},
            'answered HTTP 403 to the project request': {'STUB_CF_PROJECT_STATUS': '403'},
            'the Cloudflare API request the project request failed': {'STUB_CF_PROJECT_STATUS': 'network'},
            'the Cloudflare API request the deployments request failed': {'STUB_CF_DEPLOYMENTS_STATUS': 'network'},
        }
        for expected, environment in cases.items():
            with self.subTest(expected):
                status, _, log = self.api_check(**environment)
                self.assertNotEqual(0, status, log)
                self.assertIn(expected, log)

    def test_givenMalformedOrUnexpectedJson_whenChecked_thenRefused(self):
        envelope = "is not a successful JSON envelope"
        malformed = 'the deployments answer is malformed, incomplete (paginated) or for another project'
        cases = [
            ('a project answer that is not JSON', {'project': '<html>522</html>'}, envelope),
            ('success false', {'project': dict(self.project(), success=False)}, envelope),
            ('an error listed', {'deployments': dict(self.deployments(), errors=[{'code': 8000007}])}, envelope),
            ('a result that is not a list', {'deployments': dict(self.deployments(), result={})}, malformed),
            ('no result_info', {'deployments': {'success': True, 'errors': [], 'result': []}}, malformed),
            ('an item without an environment', {'deployments': dict(self.deployments(), result=[{'project_name': self.PROJECT}],
                                                                    result_info={'total_count': 1})}, malformed),
            ('an unknown environment', {'deployments': self.deployments('staging')}, malformed),
            ('a count that is a string', {'deployments': dict(self.deployments(), result_info={'total_count': '0'})}, malformed),
            ('two project documents, the second one valid', {'project': json.dumps({'success': False}) + json.dumps(self.project())}, envelope),
            ('two deployments documents, the second with production', {'deployments': json.dumps(self.deployments())
                                                                       + json.dumps(self.deployments('production'))}, envelope),
        ]
        for name, change, expected in cases:
            with self.subTest(name):
                status, _, log = self.api_check(**change)
                self.assertNotEqual(0, status, log)
                self.assertIn(expected, log)

    def test_givenProjectOrAccountMismatch_whenChecked_thenRefused(self):
        project_error = 'the project is not the configured Direct Upload project with the production branch main'
        cases = [
            ('another project name', {'project': self.project(name='other-project')}, project_error),
            ('a Git-connected project', {'project': self.project(source={'type': 'github'})}, project_error),
            ('another production branch', {'project': self.project(production_branch='production')}, project_error),
            ('deployments of another project', {'deployments': dict(self.deployments('preview'),
                result=[{'project_name': 'other-project', 'environment': 'preview'}])}, 'for another project'),
            ('an account ID that is not 32 hexadecimal characters', {'CLOUDFLARE_ACCOUNT_ID': 'not-an-account'}, 'the account ID is not'),
            ('a project name with a path', {'CLOUDFLARE_PAGES_PROJECT': 'docs-project/../x'}, 'the project name is not'),
            ('no token', {'CLOUDFLARE_API_TOKEN': ''}, 'no API token'),
        ]
        for name, change, expected in cases:
            with self.subTest(name):
                status, calls, log = self.api_check(**change)
                self.assertNotEqual(0, status, log)
                self.assertIn(expected, log)

    def test_givenMorePagesThanTheFirst_whenChecked_thenRefusedAsAmbiguous(self):
        # Given: the first page holds 25 preview deployments of 26 (production could be on page 2)
        status, _, log = self.api_check(deployments=self.deployments(*(['preview'] * 25), total=26))

        # Then
        self.assertNotEqual(0, status, log)
        self.assertIn('incomplete (paginated)', log)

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


    # ==================== DEPLOY STEP 5: THE UNPACK (security re-review N3) ====================

    def unpack(self, archive_bytes):
        dist = self.root / 'runner' / 'docs-dist'
        dist.mkdir(parents=True, exist_ok=True)
        (dist / 'docs-dist.tar').write_bytes(archive_bytes)
        script = step_script('deploy-preview', 'Check the upload')
        return self.run_step(script, self.root, DIST_SHA256=hashlib.sha256(archive_bytes).hexdigest())

    @staticmethod
    def archive(first_link, files=3000):
        buffer = io.BytesIO()
        with tarfile.open(fileobj=buffer, mode='w', format=tarfile.USTAR_FORMAT) as archive:
            if first_link:
                link = tarfile.TarInfo('assets/escape')
                link.type, link.linkname = tarfile.SYMTYPE, '/etc/passwd'
                archive.addfile(link)
            for number in range(files):
                data = b'x'
                info = tarfile.TarInfo(f'pages/a-long-directory-name-for-a-long-listing/page-{number:05d}/index.html')
                info.size = len(data)
                archive.addfile(info, io.BytesIO(data))
        return buffer.getvalue()

    def test_givenUploadWhoseFirstEntryIsALinkAndWhoseListingIsLong_whenUnpacked_thenRefusedEveryTime(self):
        # Given: a long listing, so that a grep that stops early would kill tar with SIGPIPE under pipefail
        bad = self.archive(first_link=True)

        # When / Then: three runs, each refused
        for attempt in range(3):
            with self.subTest(attempt=attempt):
                status, _, log = self.unpack(bad)
                self.assertNotEqual(0, status, log)
                self.assertIn('neither a file nor a directory', log)
                self.assertFalse((self.root / 'runner' / 'docs-site').exists())

    def test_givenCleanUpload_whenUnpacked_thenEveryFileIsThere(self):
        # When
        status, _, log = self.unpack(self.archive(first_link=False, files=3))

        # Then
        self.assertEqual(0, status, log)
        self.assertTrue((self.root / 'runner' / 'docs-site' / 'pages' / 'a-long-directory-name-for-a-long-listing' / 'page-00002' / 'index.html').is_file())

if __name__ == '__main__':
    unittest.main()
