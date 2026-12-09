"""Unit tests for scripts/nvd-cache.py (NVD cache stamping and fail-closed freshness gates)."""
import importlib.util
import io
import json
import contextlib
import tempfile
import unittest
from datetime import datetime, timedelta, timezone
from pathlib import Path

spec = importlib.util.spec_from_file_location('nvd_cache', Path(__file__).with_name('nvd-cache.py'))
nvd_cache = importlib.util.module_from_spec(spec)
spec.loader.exec_module(nvd_cache)


class NvdCacheTest(unittest.TestCase):

    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.data_dir = Path(self.tmp.name) / 'nvd-data'
        self.data_dir.mkdir()
        self.now = datetime(2026, 12, 10, 12, 0, 0, tzinfo=timezone.utc)

    def tearDown(self):
        self.tmp.cleanup()

    def _create_db(self, content=b'synthetic-h2-mvstore-payload'):
        db = self.data_dir / nvd_cache.DB_FILENAME
        db.write_bytes(content)
        return db

    # ==================== STAMP & VERIFY HAPPY PATH ====================

    def test_givenValidDb_whenStampedAndVerifiedWithinWindow_thenPasses(self):
        # Given
        self._create_db()
        stamp_time = self.now - timedelta(hours=6)

        # When
        meta = nvd_cache.stamp_cache(
            self.data_dir, now=stamp_time, source_workflow='NVD Refresh', source_run_id='12345')
        summary = nvd_cache.verify_cache(self.data_dir, max_age_hours=24, now=self.now)

        # Then
        self.assertEqual(1, meta['schema_version'])
        self.assertEqual('NVD Refresh', meta['source_workflow'])
        self.assertEqual('12345', meta['source_run_id'])
        self.assertEqual(meta['db_sha256'], summary['db_sha256'])
        self.assertEqual(6 * 3600, summary['age_seconds'])

    def test_givenBoundaryAgeExactly24Hours_whenVerified_thenPasses(self):
        # Given
        self._create_db()
        nvd_cache.stamp_cache(self.data_dir, now=self.now - timedelta(hours=24))

        # When
        summary = nvd_cache.verify_cache(self.data_dir, max_age_hours=24, now=self.now)

        # Then
        self.assertEqual(24 * 3600, summary['age_seconds'])

    def test_givenCliRoundTrip_whenRunViaMain_thenExitsZero(self):
        # Given
        self._create_db()

        # When
        with contextlib.redirect_stdout(io.StringIO()):
            stamp_rc = nvd_cache.main(['stamp', '--data-dir', str(self.data_dir)])
            verify_rc = nvd_cache.main(
                ['verify', '--data-dir', str(self.data_dir), '--max-age-hours', '24'])

        # Then
        self.assertEqual(0, stamp_rc)
        self.assertEqual(0, verify_rc)

    # ==================== FAIL-CLOSED VALIDATION TESTS ====================

    def test_givenMissingDirectoryOrMissingDb_whenVerified_thenFailsClosed(self):
        # Missing directory
        with self.assertRaisesRegex(nvd_cache.NvdCacheError, 'does not exist'):
            nvd_cache.verify_cache(self.data_dir / 'missing', max_age_hours=24, now=self.now)

        # Empty directory (missing odc.mv.db)
        with self.assertRaisesRegex(nvd_cache.NvdCacheError, 'Missing Dependency-Check database'):
            nvd_cache.verify_cache(self.data_dir, max_age_hours=24, now=self.now)

    def test_givenEmptyDbFile_whenStampedOrVerified_thenFailsClosed(self):
        # Given
        self._create_db(b'')

        # Then
        with self.assertRaisesRegex(nvd_cache.NvdCacheError, 'empty'):
            nvd_cache.stamp_cache(self.data_dir, now=self.now)

    def test_givenLockFilePresent_whenStampedOrVerified_thenFailsClosed(self):
        # Given
        self._create_db()
        nvd_cache.stamp_cache(self.data_dir, now=self.now)
        (self.data_dir / 'odc.mv.db.lock.db').write_text('lock', encoding='utf-8')

        # Then
        with self.assertRaisesRegex(nvd_cache.NvdCacheError, 'lock files'):
            nvd_cache.verify_cache(self.data_dir, max_age_hours=24, now=self.now)

    def test_givenMissingOrCorruptMetadata_whenVerified_thenFailsClosed(self):
        # Given: DB exists without metadata
        self._create_db()
        with self.assertRaisesRegex(nvd_cache.NvdCacheError, 'Missing NVD cache stamp'):
            nvd_cache.verify_cache(self.data_dir, max_age_hours=24, now=self.now)

        # Given: invalid JSON metadata
        (self.data_dir / nvd_cache.METADATA_FILENAME).write_text('{broken', encoding='utf-8')
        with self.assertRaisesRegex(nvd_cache.NvdCacheError, 'Unreadable'):
            nvd_cache.verify_cache(self.data_dir, max_age_hours=24, now=self.now)

    def test_givenTamperedDbOrDigestMismatch_whenVerified_thenFailsClosed(self):
        # Given
        db = self._create_db(b'initial-content')
        nvd_cache.stamp_cache(self.data_dir, now=self.now)
        db.write_bytes(b'corrupt-content')  # same length, different SHA-256

        # Then
        with self.assertRaisesRegex(nvd_cache.NvdCacheError, 'SHA-256 mismatch'):
            nvd_cache.verify_cache(self.data_dir, max_age_hours=24, now=self.now)

    def test_givenSizeMismatch_whenVerified_thenFailsClosed(self):
        # Given
        db = self._create_db(b'short')
        nvd_cache.stamp_cache(self.data_dir, now=self.now)
        db.write_bytes(b'much-longer-payload')

        # Then
        with self.assertRaisesRegex(nvd_cache.NvdCacheError, 'size mismatch'):
            nvd_cache.verify_cache(self.data_dir, max_age_hours=24, now=self.now)

    def test_givenStaleCacheOlderThan24Hours_whenVerified_thenFailsClosed(self):
        # Given
        self._create_db()
        stale_time = self.now - timedelta(hours=24, seconds=1)
        nvd_cache.stamp_cache(self.data_dir, now=stale_time)

        # Then
        with self.assertRaisesRegex(nvd_cache.NvdCacheError, 'stale'):
            nvd_cache.verify_cache(self.data_dir, max_age_hours=24, now=self.now)

    def test_givenFutureOrNaiveTimestamp_whenVerified_thenFailsClosed(self):
        # Given: timestamp 10 minutes in the future (> 5 min skew tolerance)
        self._create_db()
        nvd_cache.stamp_cache(self.data_dir, now=self.now + timedelta(minutes=10))
        with self.assertRaisesRegex(nvd_cache.NvdCacheError, 'too far ahead'):
            nvd_cache.verify_cache(self.data_dir, max_age_hours=24, now=self.now)

        # Given: naive timestamp without timezone offset
        meta_path = self.data_dir / nvd_cache.METADATA_FILENAME
        meta = json.loads(meta_path.read_text(encoding='utf-8'))
        meta['updated_at'] = '2026-12-10T11:00:00'
        meta_path.write_text(json.dumps(meta), encoding='utf-8')
        with self.assertRaisesRegex(nvd_cache.NvdCacheError, 'timezone offset'):
            nvd_cache.verify_cache(self.data_dir, max_age_hours=24, now=self.now)

    def test_givenInvalidMetadataFieldsOrMaxAge_whenVerified_thenFailsClosed(self):
        # Given
        self._create_db()
        nvd_cache.stamp_cache(self.data_dir, now=self.now)
        meta_path = self.data_dir / nvd_cache.METADATA_FILENAME
        base_meta = json.loads(meta_path.read_text(encoding='utf-8'))

        for field, bad_value in (('schema_version', True), ('schema_version', 2), ('db_file', 'evil.db')):
            mutated = dict(base_meta, **{field: bad_value})
            meta_path.write_text(json.dumps(mutated), encoding='utf-8')
            with self.subTest(field=field, bad_value=bad_value):
                with self.assertRaises(nvd_cache.NvdCacheError):
                    nvd_cache.verify_cache(self.data_dir, max_age_hours=24, now=self.now)

        meta_path.write_text(json.dumps(base_meta), encoding='utf-8')
        for bad_age in (0, -1, float('nan'), True):
            with self.subTest(bad_age=bad_age):
                with self.assertRaises(nvd_cache.NvdCacheError):
                    nvd_cache.verify_cache(self.data_dir, max_age_hours=bad_age, now=self.now)

    def test_givenCliFailure_whenMissingCache_thenExitsOne(self):
        # When
        with contextlib.redirect_stderr(io.StringIO()):
            rc = nvd_cache.main(['verify', '--data-dir', str(self.data_dir)])

        # Then
        self.assertEqual(1, rc)


if __name__ == '__main__':
    unittest.main()
