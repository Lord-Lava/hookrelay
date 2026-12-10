"""Unit tests for scripts/ci-cache-prune.py (pruning superseded Actions cache entries on main)."""
import contextlib
import importlib.util
import io
import json
import threading
import unittest
import urllib.parse
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

spec = importlib.util.spec_from_file_location('ci_cache_prune', Path(__file__).with_name('ci-cache-prune.py'))
ci_cache_prune = importlib.util.module_from_spec(spec)
spec.loader.exec_module(ci_cache_prune)

MAIN = 'refs/heads/main'
NVD = 'nvd-db-v1-Linux-'
TRIVY = 'trivy-Linux-0.76.2-'
TOKEN = 'synthetic-test-token'


def entry(cache_id, key, created_at, ref=MAIN):
    return {'id': cache_id, 'key': key, 'ref': ref, 'created_at': created_at,
            'last_accessed_at': created_at, 'size_in_bytes': 1024, 'version': 'v'}


# The shape of GET /repos/{owner}/{repo}/actions/caches observed on 2026-12-10, synthetic values.
LISTING = [
    entry(11, f'{NVD}100-1', '2026-12-08T10:00:00.000000Z'),
    entry(12, f'{NVD}200-1', '2026-12-09T10:00:00.000000Z'),
    entry(13, f'{NVD}300-1', '2026-12-09T20:33:59.556696Z'),
    entry(14, f'{NVD}400-2', '2026-12-10T08:00:00.000000Z'),
    entry(21, f'{NVD}150-1', '2026-12-08T12:00:00.000000Z', ref='refs/pull/63/merge'),
    entry(31, f'{TRIVY}100-1', '2026-12-08T09:00:00.000000Z'),
    entry(41, 'gradle-dependencies-Linux-3eb005a6', '2026-12-07T01:50:30.527130Z'),
    entry(51, f'{NVD}manual-copy', '2026-12-01T00:00:00.000000Z'),
]


def ids(entries):
    return [item['id'] for item in entries]


class FakeApi:
    """Records calls; plays a listing and optional failures."""

    def __init__(self, entries, total=None, list_error=None, failing_ids=()):
        self.entries = entries
        self.total = len(entries) if total is None else total
        self.list_error = list_error
        self.failing_ids = set(failing_ids)
        self.deleted = []
        self.listed = []

    def list_caches(self, prefix, ref):
        self.listed.append((prefix, ref))
        if self.list_error:
            raise ci_cache_prune.PruneError(self.list_error)
        return self.entries, self.total

    def delete_cache(self, cache_id):
        if cache_id in self.failing_ids:
            raise ci_cache_prune.PruneError('HTTP 500')
        self.deleted.append(cache_id)


class FakeGitHub(BaseHTTPRequestHandler):
    """A loopback stand-in for the GitHub REST cache endpoints."""
    listing = []
    requests = []
    delete_status = 204
    get_mode = 'ok'     # 'ok', 'truncated' (short body), 'bad-status' or 'redirect'
    redirect_to = ''

    def _record(self):
        type(self).requests.append((self.command, self.path, self.headers.get('Authorization'),
                                    self.headers.get('X-GitHub-Api-Version')))

    def do_GET(self):  # noqa: N802 (http.server naming)
        self._record()
        mode = type(self).get_mode
        if mode == 'bad-status':
            self.wfile.write(b'not an HTTP status line\r\n\r\n')
            self.close_connection = True
            return
        if mode == 'redirect':
            self.send_response(302)
            self.send_header('Location', type(self).redirect_to)
            self.send_header('Content-Length', '0')
            self.end_headers()
            return
        body = json.dumps({'total_count': len(self.listing), 'actions_caches': self.listing}).encode()
        self.send_response(200)
        self.send_header('Content-Type', 'application/json')
        # A truncated response announces more bytes than it sends, then closes the connection.
        self.send_header('Content-Length', str(len(body) + (100 if mode == 'truncated' else 0)))
        self.end_headers()
        self.wfile.write(body)
        if mode == 'truncated':
            self.close_connection = True

    def do_DELETE(self):  # noqa: N802
        self._record()
        self.send_response(type(self).delete_status)
        self.send_header('Content-Length', '0')
        self.end_headers()

    def log_message(self, *_):
        pass


class RedirectTarget(BaseHTTPRequestHandler):
    """Another origin a redirect points to; records whether a request arrived with credentials."""
    requests = []

    def do_GET(self):  # noqa: N802
        type(self).requests.append('Authorization' in self.headers)
        self.send_response(200)
        self.send_header('Content-Length', '2')
        self.end_headers()
        self.wfile.write(b'{}')

    def log_message(self, *_):
        pass


class PlanDeletionsTest(unittest.TestCase):

    # ==================== KEEP RULES ====================

    def test_givenFourMainEntries_whenNewestSavedAndKeepTwo_thenDeletesOnlyTheTwoOldestOfThePrefix(self):
        # When
        deletions = ci_cache_prune.plan_deletions(LISTING, NVD, MAIN, f'{NVD}400-2', keep=2)

        # Then: the pull request entry, the other prefixes and the foreign key shape stay
        self.assertEqual([11, 12], ids(deletions))

    def test_givenKeepOne_whenPlanned_thenOnlyTheSavedEntryRemains(self):
        # When
        deletions = ci_cache_prune.plan_deletions(LISTING, NVD, MAIN, f'{NVD}400-2', keep=1)

        # Then
        self.assertEqual([11, 12, 13], ids(deletions))

    def test_givenNewerEntryFromAConcurrentRun_whenPlanned_thenNeitherItNorTheSavedEntryIsDeleted(self):
        # Given: 400-2 was saved after this run's 300-1
        saved = f'{NVD}300-1'

        # When
        deletions = ci_cache_prune.plan_deletions(LISTING, NVD, MAIN, saved, keep=1)

        # Then
        self.assertEqual([11, 12], ids(deletions))

    def test_givenKeepPlusOneEntriesNewerThanTheSavedOne_whenPlanned_thenNoneOfThemIsDeleted(self):
        # Given: three entries (keep + 1) of concurrent runs were saved after this run's 300-1
        newer = [entry(14, f'{NVD}400-2', '2026-12-10T08:00:00Z'),
                 entry(15, f'{NVD}500-1', '2026-12-10T09:00:00Z'),
                 entry(16, f'{NVD}600-1', '2026-12-10T10:00:00Z')]
        listing = [item for item in LISTING if item['id'] != 14] + newer

        # When
        deletions = ci_cache_prune.plan_deletions(listing, NVD, MAIN, f'{NVD}300-1', keep=2)

        # Then: only entries older than the saved one go; 14 is past the keep window but newer
        self.assertEqual([11, 12], ids(deletions))
        self.assertFalse({14, 15, 16} & set(ids(deletions)))

    def test_givenOnlyTheSavedEntry_whenPlanned_thenNothingIsDeleted(self):
        # Given
        listing = [entry(13, f'{NVD}300-1', '2026-12-09T20:33:59Z')]

        # When / Then
        self.assertEqual([], ci_cache_prune.plan_deletions(listing, NVD, MAIN, f'{NVD}300-1', keep=2))

    def test_givenTrivyPrefix_whenPlanned_thenNvdAndGradleEntriesAreNeverCandidates(self):
        # Given
        listing = LISTING + [entry(32, f'{TRIVY}500-1', '2026-12-10T09:00:00Z'),
                             entry(33, f'{TRIVY}600-1', '2026-12-10T10:00:00Z')]

        # When
        deletions = ci_cache_prune.plan_deletions(listing, TRIVY, MAIN, f'{TRIVY}600-1', keep=2)

        # Then
        self.assertEqual([31], ids(deletions))

    # ==================== FAIL-SAFE RULES ====================

    def test_givenSavedKeyNotListedOrOnlyOnAnotherRef_whenPlanned_thenRefusesToPrune(self):
        cases = {
            'not listed': f'{NVD}999-1',
            'pull request entry only': f'{NVD}150-1',
        }
        for case, saved in cases.items():
            with self.subTest(case):
                # When / Then
                with self.assertRaisesRegex(ci_cache_prune.PruneError, 'nothing pruned'):
                    ci_cache_prune.plan_deletions(LISTING, NVD, MAIN, saved, keep=2)

    def test_givenMalformedCandidate_whenPlanned_thenRefusesToPrune(self):
        cases = {
            'missing created_at': {'id': 9, 'key': f'{NVD}1-1', 'ref': MAIN},
            'naive created_at': entry(9, f'{NVD}1-1', '2026-12-08T10:00:00'),
            'unparsable created_at': entry(9, f'{NVD}1-1', 'yesterday'),
            'string id': dict(entry(9, f'{NVD}1-1', '2026-12-08T10:00:00Z'), id='9'),
            'boolean id': dict(entry(9, f'{NVD}1-1', '2026-12-08T10:00:00Z'), id=True),
        }
        for case, bad in cases.items():
            with self.subTest(case):
                # When / Then
                with self.assertRaises(ci_cache_prune.PruneError):
                    ci_cache_prune.plan_deletions(LISTING + [bad], NVD, MAIN, f'{NVD}400-2', keep=2)


class PruneTest(unittest.TestCase):

    def _prune(self, api, saved=f'{NVD}400-2', keep=2):
        output = io.StringIO()
        with contextlib.redirect_stdout(output):
            deleted = ci_cache_prune.prune(api, NVD, MAIN, saved, keep)
        return deleted, output.getvalue()

    # ==================== DELETION TESTS ====================

    def test_givenSupersededEntries_whenPruned_thenDeletesThemOldestFirstAndReports(self):
        # Given
        api = FakeApi(LISTING)

        # When
        deleted, output = self._prune(api)

        # Then
        self.assertEqual(2, deleted)
        self.assertEqual([11, 12], api.deleted)
        self.assertEqual([(NVD, MAIN)], api.listed)
        self.assertIn('deleted 2', output)
        self.assertNotIn('::warning::', output)

    # ==================== WARN, NEVER FAIL ====================

    def test_givenListingFails_whenPruned_thenWarnsAndDeletesNothing(self):
        # Given
        api = FakeApi(LISTING, list_error='GET answered HTTP 403')

        # When
        deleted, output = self._prune(api)

        # Then
        self.assertEqual(0, deleted)
        self.assertEqual([], api.deleted)
        self.assertIn('::warning::cache prune: GET answered HTTP 403', output)

    def test_givenOneDeleteFails_whenPruned_thenWarnsAndStillDeletesTheOthers(self):
        # Given
        api = FakeApi(LISTING, failing_ids={11})

        # When
        deleted, output = self._prune(api)

        # Then
        self.assertEqual(1, deleted)
        self.assertEqual([12], api.deleted)
        self.assertIn(f'::warning::cache prune: could not delete {NVD}100-1 (id 11)', output)

    def test_givenSavedEntryMissing_whenPruned_thenWarnsAndDeletesNothing(self):
        # Given
        api = FakeApi(LISTING)

        # When
        deleted, output = self._prune(api, saved=f'{NVD}999-1')

        # Then
        self.assertEqual(0, deleted)
        self.assertEqual([], api.deleted)
        self.assertIn('nothing pruned', output)

    def test_givenMoreEntriesThanOnePage_whenPruned_thenWarnsAndPrunesTheListedOnes(self):
        # Given
        api = FakeApi(LISTING, total=150)

        # When
        deleted, output = self._prune(api)

        # Then
        self.assertEqual(2, deleted)
        self.assertIn('150 entries match', output)


class MainTest(unittest.TestCase):

    def setUp(self):
        FakeGitHub.listing = LISTING
        FakeGitHub.requests = []
        FakeGitHub.delete_status = 204
        FakeGitHub.get_mode = 'ok'
        RedirectTarget.requests = []
        self.server = ThreadingHTTPServer(('127.0.0.1', 0), FakeGitHub)
        self.thread = threading.Thread(target=self.server.serve_forever, daemon=True)
        self.thread.start()
        self.environ = {'GITHUB_TOKEN': TOKEN, 'GITHUB_REPOSITORY': 'owner/repo',
                        'GITHUB_API_URL': f'http://127.0.0.1:{self.server.server_port}'}

    def tearDown(self):
        self.server.shutdown()
        self.server.server_close()
        self.thread.join(timeout=5)

    def _main(self, *argv, environ=None):
        output = io.StringIO()
        with contextlib.redirect_stdout(output):
            rc = ci_cache_prune.main(list(argv), environ=self.environ if environ is None else environ)
        return rc, output.getvalue()

    # ==================== GITHUB API TESTS ====================

    def test_givenLoopbackApi_whenMainRuns_thenListsByPrefixAndRefThenDeletesById(self):
        # When
        rc, output = self._main('--prefix', NVD, '--saved-key', f'{NVD}400-2')

        # Then
        self.assertEqual(0, rc)
        methods = [(method, urllib.parse.urlsplit(path).path) for method, path, _, _ in FakeGitHub.requests]
        self.assertEqual([('GET', '/repos/owner/repo/actions/caches'),
                          ('DELETE', '/repos/owner/repo/actions/caches/11'),
                          ('DELETE', '/repos/owner/repo/actions/caches/12')], methods)
        query = urllib.parse.parse_qs(urllib.parse.urlsplit(FakeGitHub.requests[0][1]).query)
        self.assertEqual({'key': [NVD], 'ref': [MAIN], 'sort': ['created_at'], 'direction': ['desc'],
                          'per_page': ['100']}, query)
        self.assertTrue(all(auth == f'Bearer {TOKEN}' and version == '2022-11-28'
                            for _, _, auth, version in FakeGitHub.requests))
        self.assertFalse(TOKEN in output, 'the token was printed')

    def test_givenDeleteAnswers500_whenMainRuns_thenWarnsAndExitsZero(self):
        # Given
        FakeGitHub.delete_status = 500

        # When
        rc, output = self._main('--prefix', NVD, '--saved-key', f'{NVD}400-2')

        # Then
        self.assertEqual(0, rc)
        self.assertEqual(2, output.count('::warning::'))
        self.assertIn('HTTP 500', output)
        self.assertFalse(TOKEN in output, 'the token was printed')

    def test_givenTruncatedOrMalformedListingResponse_whenMainRuns_thenWarnsExitsZeroAndDeletesNothing(self):
        for mode, expected in (('truncated', 'IncompleteRead'), ('bad-status', 'BadStatusLine')):
            with self.subTest(mode):
                # Given
                FakeGitHub.get_mode = mode
                FakeGitHub.requests = []

                # When
                rc, output = self._main('--prefix', NVD, '--saved-key', f'{NVD}400-2')

                # Then
                self.assertEqual(0, rc)
                self.assertIn('::warning::cache prune:', output)
                self.assertIn(expected, output)
                self.assertEqual(['GET'], [method for method, _, _, _ in FakeGitHub.requests])

    def test_givenListingRedirectsToAnotherOrigin_whenMainRuns_thenRefusesToFollowAndSendsNoToken(self):
        # Given
        target = ThreadingHTTPServer(('127.0.0.1', 0), RedirectTarget)
        thread = threading.Thread(target=target.serve_forever, daemon=True)
        thread.start()
        self.addCleanup(thread.join, 5)
        self.addCleanup(target.server_close)
        self.addCleanup(target.shutdown)
        FakeGitHub.get_mode = 'redirect'
        FakeGitHub.redirect_to = f'http://127.0.0.1:{target.server_port}/elsewhere'

        # When
        rc, output = self._main('--prefix', NVD, '--saved-key', f'{NVD}400-2')

        # Then
        self.assertEqual(0, rc)
        self.assertIn('answered HTTP 302', output)
        self.assertEqual([], RedirectTarget.requests)
        self.assertEqual(['GET'], [method for method, _, _, _ in FakeGitHub.requests])

    def test_givenUnreachableApi_whenMainRuns_thenWarnsAndExitsZero(self):
        # Given
        self.server.shutdown()
        self.server.server_close()

        # When
        rc, output = self._main('--prefix', NVD, '--saved-key', f'{NVD}400-2')

        # Then
        self.assertEqual(0, rc)
        self.assertIn('::warning::cache prune:', output)

    # ==================== ARGUMENT TESTS ====================

    def test_givenInvalidArgumentsOrEnvironment_whenMainRuns_thenExitsTwoWithoutRequests(self):
        valid = ['--prefix', NVD, '--saved-key', f'{NVD}400-2']
        cases = {
            'empty prefix': (['--prefix', '', '--saved-key', f'{NVD}400-2'], None),
            'prefix without dash': (['--prefix', 'nvd', '--saved-key', 'nvd400-2'], None),
            'saved key of another prefix': (['--prefix', NVD, '--saved-key', f'{TRIVY}400-2'], None),
            'saved key without run suffix': (['--prefix', NVD, '--saved-key', f'{NVD}latest'], None),
            'short ref': (valid + ['--ref', 'main'], None),
            'keep zero': (valid + ['--keep', '0'], None),
            'no token': (valid, {'GITHUB_REPOSITORY': 'owner/repo'}),
            'bad repository': (valid, {'GITHUB_TOKEN': TOKEN, 'GITHUB_REPOSITORY': 'owner/repo/x'}),
            'plain http api': (valid, {'GITHUB_TOKEN': TOKEN, 'GITHUB_REPOSITORY': 'owner/repo',
                                       'GITHUB_API_URL': 'http://api.example.test'}),
        }
        for case, (argv, environ) in cases.items():
            with self.subTest(case):
                # When
                with contextlib.redirect_stderr(io.StringIO()) as error:
                    with self.assertRaises(SystemExit) as raised:
                        self._main(*argv, environ=environ)

                # Then
                self.assertEqual(2, raised.exception.code)
                self.assertFalse(TOKEN in error.getvalue(), 'the token was printed')
        self.assertEqual([], FakeGitHub.requests)


if __name__ == '__main__':
    unittest.main()
