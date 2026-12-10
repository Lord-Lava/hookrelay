"""Unit tests for scripts/gradle-seed.sh, the dependency seed of the backend image build.

The seed is a copy of the restored Gradle module cache without its lock files (backend/Dockerfile,
stage gradle-seed; docs/testing.md, "Caches"). Nothing outside caches/modules-2 may reach it.
"""
import os
import subprocess
import tempfile
import unittest
from pathlib import Path

SCRIPT = Path(__file__).with_name('gradle-seed.sh')

# A module cache as Gradle 9.9.3 lays it out, with the files a copy must leave behind.
MODULE_FILES = {
    'files-2.1/org.example/lib/1.0/0a1b/lib-1.0.jar': b'jar bytes',
    'files-2.1/org.example/lib/1.0/2c3d/lib-1.0.pom': b'<project/>',
    'metadata-2.107/descriptors/org.example/lib/1.0/abc/descriptor.bin': b'\x00\x01',
    'metadata-2.107/module-metadata.bin': b'\x02',
}
LOCK_FILES = ('modules-2.lock', 'metadata-2.107/module-metadata.lock', 'gc.properties')
# Other parts of ~/.gradle/caches: task outputs and derived files, never dependency artifacts.
OUTSIDE_MODULES = ('build-cache-1/0123abcd', 'transforms-4/x/transformed/lib.jar', 'jars-9/abc/buildSrc.jar')


class GradleSeedTest(unittest.TestCase):

    def setUp(self):
        self._directory = tempfile.TemporaryDirectory()
        self.tmp = Path(self._directory.name)
        self.gradle_home = self.tmp / 'gradle-home'
        self.seed = self.tmp / 'seed'

    def tearDown(self):
        self._directory.cleanup()

    def _write_cache(self, with_modules=True):
        caches = self.gradle_home / 'caches'
        files = {f'modules-2/{name}': content for name, content in MODULE_FILES.items()} if with_modules else {}
        files.update({f'modules-2/{name}': b'lock' for name in LOCK_FILES} if with_modules else {})
        files.update({name: b'output' for name in OUTSIDE_MODULES})
        for name, content in files.items():
            path = caches / name
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_bytes(content)

    def _run(self, *arguments):
        environment = dict(os.environ, GRADLE_USER_HOME=str(self.gradle_home))
        return subprocess.run(['bash', str(SCRIPT), *arguments], env=environment,
                              capture_output=True, text=True, check=False, timeout=30)

    def _seed_files(self):
        return {str(path.relative_to(self.seed)): path.read_bytes()
                for path in self.seed.rglob('*') if path.is_file()}

    # ==================== COPY TESTS ====================

    def test_givenRestoredModuleCache_whenSeeded_thenModulesAreCopiedWithoutLockFiles(self):
        # Given
        self._write_cache()

        # When
        result = self._run(str(self.seed))

        # Then
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertEqual({f'modules-2/{name}': content for name, content in MODULE_FILES.items()}, self._seed_files())
        self.assertIn(f'gradle-seed: {len(MODULE_FILES)} files', result.stdout)

    def test_givenCacheWithBuildOutputs_whenSeeded_thenNothingOutsideModulesIsCopied(self):
        # Given: the build cache, transforms and compiled scripts sit next to modules-2
        self._write_cache()

        # When
        self._run(str(self.seed))

        # Then
        self.assertEqual(['modules-2'], sorted(path.name for path in self.seed.iterdir()))

    def test_givenSeedTaken_whenLiveCacheChangesLater_thenTheSeedIsUnchanged(self):
        # Given: a later Gradle run on the runner writes to the live cache while the image builds
        self._write_cache()
        self._run(str(self.seed))
        before = self._seed_files()

        # When
        (self.gradle_home / 'caches/modules-2/files-2.1/org.example/lib/1.0/0a1b/lib-1.0.jar').write_bytes(b'new')

        # Then
        self.assertEqual(before, self._seed_files())

    def test_givenNoModuleCache_whenSeeded_thenTheSeedIsEmptyAndTheImageDownloadsEverything(self):
        # Given: nothing restored, only unrelated caches
        self._write_cache(with_modules=False)

        # When
        result = self._run(str(self.seed))

        # Then
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertEqual([], list(self.seed.iterdir()))
        self.assertIn('the image build downloads every dependency', result.stdout)

    def test_givenCacheHoldingASymlink_whenSeeded_thenRefusedAndNothingCopied(self):
        for target in ('/etc/passwd', 'lib-1.0.jar'):
            with self.subTest(target=target):
                # Given: a symlink planted in the restored cache, absolute or relative
                self._write_cache()
                link = self.gradle_home / 'caches/modules-2/files-2.1/org.example/lib/1.0/0a1b/link.jar'
                link.symlink_to(target)

                # When
                result = self._run(str(self.seed))

                # Then
                self.assertEqual(1, result.returncode)
                self.assertIn('link.jar is not a regular file or directory', result.stderr)
                self.assertEqual([], list(self.seed.iterdir()))
                link.unlink()
                self.seed.rmdir()

    # ==================== USAGE TESTS ====================

    def test_givenNonEmptySeedDirectory_whenSeeded_thenRefusedAndLeftUntouched(self):
        # Given: a seed directory that something else has already filled
        self._write_cache()
        planted = self.seed / 'modules-2' / 'planted.jar'
        planted.parent.mkdir(parents=True)
        planted.write_bytes(b'planted')

        # When
        result = self._run(str(self.seed))

        # Then
        self.assertEqual(2, result.returncode)
        self.assertIn('is not an empty directory', result.stderr)
        self.assertEqual({'modules-2/planted.jar': b'planted'}, self._seed_files())

    def test_givenWrongArguments_whenRun_thenUsageError(self):
        for arguments in ((), ('',), ('a', 'b')):
            with self.subTest(arguments=arguments):
                # When
                result = self._run(*arguments)

                # Then
                self.assertEqual(2, result.returncode)
                self.assertIn('usage: scripts/gradle-seed.sh SEED_DIR', result.stderr)


if __name__ == '__main__':
    unittest.main()
