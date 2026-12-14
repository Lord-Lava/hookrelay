"""Unit tests for scripts/ci-images.py (the Verify workflow's hand-over of the images job's images).

A fake docker first on PATH stands in for the daemon: `image inspect` answers from a file of IDs,
`save` writes a marker for the image (or nothing, or fails, for one image), `load` records what it
received and can fail for one image. gzip and gunzip are the real tools, except where a test puts a
failing gzip first on PATH. Tests follow givenX_whenY_thenZ.
"""
import contextlib
import gzip
import importlib.util
import io
import json
import os
import re
import shutil
import tempfile
import unittest
from pathlib import Path
from unittest import mock

SCRIPT = Path(__file__).with_name('ci-images.py')
_spec = importlib.util.spec_from_file_location('ci_images', SCRIPT)
ci_images = importlib.util.module_from_spec(_spec)
_spec.loader.exec_module(ci_images)

ID_A = 'sha256:' + 'a' * 64
ID_B = 'sha256:' + 'b' * 64
ID_C = 'sha256:' + 'c' * 64
BOTH = ('--image', 'hookrelay-review:local', '--image', 'hookrelay-newman:ci')
FAKE_DOCKER = r'''#!/usr/bin/env bash
state="$(dirname "$0")"
case "$1 $2" in
  "image inspect")
    line=$(grep -F -- "$5=" "$state/ids" | tail -n 1) || exit 1
    printf '%s\n' "${line#*=}" ;;
  "save "*)
    [ "$2" = "$(cat "$state/fail-save" 2>/dev/null)" ] && exit 3
    [ "$2" = "$(cat "$state/empty-save" 2>/dev/null)" ] && exit 0
    printf 'image:%s\n' "$2" ;;
  "load ")
    content=$(head -n 1 | tr -d '\0')
    cat > /dev/null
    printf '%s\n' "$content" >> "$state/loaded"
    [ -f "$state/nonutf8-load" ] && printf 'Loaded non-utf8: \260\377\n'
    [ "$content" = "image:$(cat "$state/fail-load" 2>/dev/null)" ] && exit 4
    printf 'Loaded image: %s\n' "${content#image:}" ;;
  *) exit 64 ;;
esac
'''


class CiImagesTest(unittest.TestCase):

    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.root = Path(self.temp.name)
        self.bin = self.root / 'bin'
        self.bin.mkdir()
        (self.bin / 'docker').write_text(FAKE_DOCKER)
        (self.bin / 'docker').chmod(0o755)
        self.ids('hookrelay-review:local', ID_A)
        self.ids('hookrelay-newman:ci', ID_B)
        self.directory = self.root / 'images'
        self.previous_path = os.environ['PATH']
        os.environ['PATH'] = f'{self.bin}{os.pathsep}{self.previous_path}'

    def tearDown(self):
        os.environ['PATH'] = self.previous_path
        self.temp.cleanup()

    def ids(self, image, found):
        with open(self.bin / 'ids', 'a', encoding='utf-8') as handle:
            handle.write(f'{image}={found}\n')

    def run_main(self, *argv):
        out = io.StringIO()
        with contextlib.redirect_stdout(out):
            status = ci_images.main(list(argv))
        return status, out.getvalue()

    def saved(self):
        output = self.root / 'github-output'
        output.unlink(missing_ok=True)
        status, _ = self.run_main('save', '--dir', str(self.directory), '--output', str(output),
                                  'hookrelay-review:local', 'hookrelay-newman:ci')
        self.assertEqual(0, status)
        return output.read_text(encoding='utf-8').strip().removeprefix('image_ids=')

    # ==================== SAVE ====================

    def test_givenBuiltImages_whenSaved_thenOneGzipArchiveEachAManifestAndTheJobOutput(self):
        # When
        expected = self.saved()

        # Then
        self.assertEqual(f'hookrelay-review:local={ID_A} hookrelay-newman:ci={ID_B}', expected)
        manifest = json.loads((self.directory / 'images.json').read_text(encoding='utf-8'))
        self.assertEqual({'hookrelay-review:local': {'archive': 'hookrelay-review_local.tar.gz', 'id': ID_A},
                          'hookrelay-newman:ci': {'archive': 'hookrelay-newman_ci.tar.gz', 'id': ID_B}}, manifest)
        with gzip.open(self.directory / 'hookrelay-newman_ci.tar.gz', 'rt') as archive:
            self.assertEqual('image:hookrelay-newman:ci\n', archive.read())

    def test_givenFailingDockerSave_whenSaved_thenFailureNamesTheImageAndNoOutputIsWritten(self):
        # Given
        (self.bin / 'fail-save').write_text('hookrelay-newman:ci')
        output = self.root / 'github-output'

        # When
        status, out = self.run_main('save', '--dir', str(self.directory), '--output', str(output),
                                    'hookrelay-review:local', 'hookrelay-newman:ci')

        # Then
        self.assertEqual(1, status)
        self.assertIn('hookrelay-newman:ci: docker save exited 3', out)
        self.assertFalse(output.exists())
        self.assertFalse((self.directory / 'images.json').exists())

    def test_givenFailingGzip_whenSaved_thenFailureNamesGzipEvenThoughItWroteAnArchive(self):
        # Given: a gzip that compresses correctly but exits 5 (the archive alone looks fine)
        real_gzip = shutil.which('gzip', path=self.previous_path)
        (self.bin / 'gzip').write_text(f'#!/usr/bin/env bash\n"{real_gzip}" "$@"\nexit 5\n')
        (self.bin / 'gzip').chmod(0o755)

        # When
        status, out = self.run_main('save', '--dir', str(self.directory), 'hookrelay-review:local')

        # Then
        self.assertEqual(1, status)
        self.assertIn('hookrelay-review:local: docker save exited 0, gzip exited 5', out)
        self.assertFalse((self.directory / 'images.json').exists())

    def test_givenImageNamedTwice_whenSaved_thenRefusedBeforeAnythingIsWritten(self):
        # When
        status, out = self.run_main('save', '--dir', str(self.directory), 'hookrelay-review:local',
                                    'hookrelay-review:local')

        # Then
        self.assertEqual(1, status)
        self.assertIn('an image is named twice', out)
        self.assertFalse((self.directory / 'images.json').exists())

    def test_givenEmptyImageStream_whenSaved_thenTheEmptyArchiveIsRefused(self):
        # Given: docker save exits 0 but writes nothing
        (self.bin / 'empty-save').write_text('hookrelay-review:local')

        # When
        status, out = self.run_main('save', '--dir', str(self.directory), 'hookrelay-review:local')

        # Then
        self.assertEqual(1, status)
        self.assertIn('hookrelay-review_local.tar.gz holds no image data', out)
        self.assertFalse((self.directory / 'images.json').exists())

    def test_givenCrashingSaveWorker_whenSaved_thenTheCrashFailsTheSave(self):
        cases = {'an unexpected exception': ValueError('unexpected'),
                 'a worker that ends without a result': SystemExit(0)}
        real = ci_images.pipeline
        for number, (label, crash) in enumerate(cases.items()):
            with self.subTest(case=label):
                # Given: the pipeline of one image raises what the first version of the worker missed
                def pipeline(first, second, crash=crash, **kwargs):
                    if first == ['docker', 'save', 'hookrelay-newman:ci']:
                        raise crash
                    return real(first, second, **kwargs)

                output = self.root / f'github-output-{number}'

                # When
                with mock.patch.object(ci_images, 'pipeline', side_effect=pipeline):
                    status, out = self.run_main('save', '--dir', str(self.directory), '--output', str(output),
                                                'hookrelay-review:local', 'hookrelay-newman:ci')

                # Then
                self.assertEqual(1, status)
                self.assertIn('hookrelay-newman:ci', out)
                self.assertFalse(output.exists())
                self.assertFalse((self.directory / 'images.json').exists())

    def test_givenImageWithoutSha256Id_whenSaved_thenRefused(self):
        # Given
        self.ids('hookrelay-review:local', 'not-a-digest')

        # When
        status, out = self.run_main('save', '--dir', str(self.directory), 'hookrelay-review:local')

        # Then
        self.assertEqual(1, status)
        self.assertIn('hookrelay-review:local: no sha256 image ID', out)

    # ==================== LOAD ====================

    def test_givenSavedImages_whenLoadedWithTheRecordedIds_thenEveryImageLoadedAndChecked(self):
        # Given
        expected = self.saved()

        # When
        status, out = self.run_main('load', '--dir', str(self.directory), '--expect', expected, '--count', '2', *BOTH)

        # Then
        self.assertEqual(0, status, out)
        self.assertEqual(['image:hookrelay-newman:ci', 'image:hookrelay-review:local'],
                         sorted((self.bin / 'loaded').read_text().split()))
        self.assertIn(f'hookrelay-review:local {ID_A}', out)
        self.assertIn(f'hookrelay-newman:ci {ID_B}', out)

    def test_givenLoadedImageWithAnotherId_whenLoaded_thenFailureNamesBothIds(self):
        # Given: the daemon holds a different image under the tag after the load
        expected = self.saved()
        self.ids('hookrelay-review:local', ID_C)

        # When
        status, out = self.run_main('load', '--dir', str(self.directory), '--expect', expected, '--count', '2', *BOTH)

        # Then
        self.assertEqual(1, status)
        self.assertIn(f'hookrelay-review:local is {ID_C}, but the images job built {ID_A}', out)

    def test_givenExpectedIdsThatDisagreeWithTheArtifact_whenLoaded_thenRefusedBeforeLoading(self):
        cases = {
            'wrong count': (f'hookrelay-review:local={ID_A} hookrelay-newman:ci={ID_B}', '3', 'recorded 2 image IDs, expected 3'),
            'empty output': ('', '2', 'recorded 0 image IDs, expected 2'),
            'another image set': (f'hookrelay-review:local={ID_A} hookrelay-other:ci={ID_B}', '2', 'the artifact holds'),
            'another ID': (f'hookrelay-review:local={ID_C} hookrelay-newman:ci={ID_B}', '2', 'does not match the recorded ID'),
            'malformed pair': (f'hookrelay-review:local {ID_B}', '2', 'malformed image ID pair'),
            'duplicate image': (f'hookrelay-review:local={ID_A} hookrelay-review:local={ID_A}', '2', 'appears twice'),
        }
        self.saved()
        for label, (expected, count, message) in cases.items():
            with self.subTest(case=label):
                # When
                status, out = self.run_main('load', '--dir', str(self.directory), '--expect', expected, '--count', count,
                                            '--image', 'hookrelay-review:local')

                # Then
                self.assertEqual(1, status)
                self.assertIn(message, out)
                self.assertFalse((self.bin / 'loaded').exists())

    def test_givenRequiredSubset_whenLoaded_thenOnlyThoseArchivesAreLoadedAndChecked(self):
        # Given: the artifact holds both images; this job needs only Newman
        expected = self.saved()

        # When
        status, out = self.run_main('load', '--dir', str(self.directory), '--expect', expected, '--count', '2',
                                    '--image', 'hookrelay-newman:ci')

        # Then
        self.assertEqual(0, status, out)
        self.assertEqual(['image:hookrelay-newman:ci'], (self.bin / 'loaded').read_text().split())
        self.assertIn(f'hookrelay-newman:ci {ID_B}', out)
        self.assertNotIn(f'hookrelay-review:local {ID_A}', out)

    def test_givenUnrequestedArchiveMissingOrEmpty_whenLoaded_thenRefusedBeforeLoading(self):
        cases = {
            'missing': lambda path: path.unlink(),
            'empty gzip': lambda path: path.write_bytes(gzip.compress(b'')),
        }
        for label, mutate in cases.items():
            with self.subTest(case=label):
                # Given: another recorded image's archive is broken while requesting only Newman
                expected = self.saved()
                mutate(self.directory / 'hookrelay-review_local.tar.gz')
                (self.bin / 'loaded').unlink(missing_ok=True)

                # When
                status, out = self.run_main('load', '--dir', str(self.directory), '--expect', expected, '--count', '2',
                                            '--image', 'hookrelay-newman:ci')

                # Then
                self.assertEqual(1, status)
                self.assertIn('hookrelay-review:local:', out)
                self.assertFalse((self.bin / 'loaded').exists())

    def test_givenRequiredImagesThatTheImagesJobDidNotRecord_whenLoaded_thenRefusedBeforeLoading(self):
        cases = {
            'an unknown image': (('--image', 'hookrelay-other:local'), 'which the images job did not record'),
            'an image named twice': (('--image', 'hookrelay-newman:ci', '--image', 'hookrelay-newman:ci'),
                                     'named twice in --image'),
        }
        expected = self.saved()
        for label, (images, message) in cases.items():
            with self.subTest(case=label):
                # When
                status, out = self.run_main('load', '--dir', str(self.directory), '--expect', expected, '--count', '2',
                                            *images)

                # Then
                self.assertEqual(1, status)
                self.assertIn(message, out)
                self.assertFalse((self.bin / 'loaded').exists())

    def test_givenNoRequiredImage_whenArgumentsParsed_thenUsageError(self):
        # When / Then
        with contextlib.redirect_stderr(io.StringIO()), self.assertRaises(SystemExit) as raised:
            ci_images.main(['load', '--dir', str(self.directory), '--expect', '', '--count', '0'])
        self.assertEqual(2, raised.exception.code)

    def test_givenManifestNamingAnotherArchive_whenLoaded_thenRefusedBeforeLoading(self):
        # Given: the manifest points one image at another (present) archive; its ID still matches
        expected = self.saved()
        manifest_path = self.directory / 'images.json'
        manifest = json.loads(manifest_path.read_text(encoding='utf-8'))
        shutil.copy(self.directory / 'hookrelay-review_local.tar.gz', self.directory / 'other.tar.gz')
        manifest['hookrelay-review:local']['archive'] = 'other.tar.gz'
        manifest_path.write_text(json.dumps(manifest), encoding='utf-8')

        # When
        status, out = self.run_main('load', '--dir', str(self.directory), '--expect', expected, '--count', '2', *BOTH)

        # Then
        self.assertEqual(1, status)
        self.assertIn("hookrelay-review:local: the artifact manifest names archive 'other.tar.gz'", out)
        self.assertFalse((self.bin / 'loaded').exists())

    def test_givenTruncatedArchive_whenLoaded_thenTheGunzipFailureFailsTheLoad(self):
        # Given: a large archive cut in half; its first bytes still decompress, so only gunzip notices
        expected = self.saved()
        archive = self.directory / 'hookrelay-newman_ci.tar.gz'
        with gzip.open(archive, 'wb') as handle:
            handle.write(b'image:hookrelay-newman:ci\n' + os.urandom(256 * 1024))
        archive.write_bytes(archive.read_bytes()[:128 * 1024])

        # When
        status, out = self.run_main('load', '--dir', str(self.directory), '--expect', expected, '--count', '2', *BOTH)

        # Then
        self.assertEqual(1, status)
        self.assertRegex(out, r'hookrelay-newman:ci: gunzip exited [1-9][0-9]*, docker load exited 0')

    def test_givenNonUtf8DockerLoadOutput_whenLoaded_thenReplacedWithoutFailing(self):
        # Given: docker load emits bytes outside UTF-8 alongside valid status output
        expected = self.saved()
        (self.bin / 'nonutf8-load').write_text('yes')

        # When
        status, out = self.run_main('load', '--dir', str(self.directory), '--expect', expected, '--count', '2',
                                    '--image', 'hookrelay-newman:ci')

        # Then
        self.assertEqual(0, status, out)
        self.assertIn('Loaded non-utf8: \ufffd\ufffd', out)
        self.assertIn(f'hookrelay-newman:ci {ID_B}', out)

    def test_givenCorruptOrEmptyArchive_whenLoaded_thenRefusedBeforeDockerLoad(self):
        cases = {'not gzip data': (b'this is not gzip', 'is not a readable gzip archive'),
                 'an empty file': (b'', 'holds no image data'),
                 'gzip of nothing': (gzip.compress(b''), 'holds no image data')}
        for label, (content, message) in cases.items():
            with self.subTest(case=label):
                # Given
                expected = self.saved()
                (self.directory / 'hookrelay-review_local.tar.gz').write_bytes(content)
                (self.bin / 'loaded').unlink(missing_ok=True)

                # When
                status, out = self.run_main('load', '--dir', str(self.directory), '--expect', expected, '--count', '2',
                                            '--image', 'hookrelay-review:local')

                # Then
                self.assertEqual(1, status)
                self.assertIn(f'hookrelay-review:local: hookrelay-review_local.tar.gz {message}', out)
                self.assertFalse((self.bin / 'loaded').exists())

    def test_givenFailingDockerLoad_whenLoaded_thenFailureNamesTheImage(self):
        # Given
        expected = self.saved()
        (self.bin / 'fail-load').write_text('hookrelay-newman:ci')

        # When
        status, out = self.run_main('load', '--dir', str(self.directory), '--expect', expected, '--count', '2', *BOTH)

        # Then
        self.assertEqual(1, status)
        self.assertIn('hookrelay-newman:ci: gunzip exited 0, docker load exited 4', out)

    def test_givenMissingManifest_whenLoaded_thenRefused(self):
        # When
        status, out = self.run_main('load', '--dir', str(self.directory), '--expect', f'hookrelay-review:local={ID_A}',
                                    '--count', '1', '--image', 'hookrelay-review:local')

        # Then
        self.assertEqual(1, status)
        self.assertIn('images.json: unreadable', out)

    # ==================== WORKFLOW ====================

    def test_givenVerifyWorkflow_whenImageJobsRead_thenImagesSavesAllFiveAndEachJobLoadsExactlyWhatItNeeds(self):
        # Given
        workflow = (Path(__file__).resolve().parent.parent / '.github' / 'workflows' / 'verify.yml').read_text(
            encoding='utf-8')
        stack = ['hookrelay-review:local', 'hookrelay-postgres:local', 'hookrelay-keycloak:local',
                 'hookrelay-frontend:local']
        wanted = {'image-smoke': ['hookrelay-review:local', 'hookrelay-newman:ci'], 'image-topology': stack,
                  'image-scans': stack + ['hookrelay-newman:ci'], 'frontend-e2e': stack, 'docs-site-quickstart': stack}

        def job(name):
            start = workflow.index(f'\n  {name}:\n')
            following = re.search(r'\n  [a-z0-9-]+:\n', workflow[start + 1:])
            return workflow[start:start + 1 + following.start()] if following else workflow[start:]

        # When
        saves = [line for line in workflow.splitlines() if 'python3 scripts/ci-images.py save' in line]
        loads = {name: [line for line in job(name).splitlines() if 'python3 scripts/ci-images.py load' in line]
                 for name in wanted}

        # Then: one save of the five images; each loading job checks the five recorded IDs and loads
        # exactly the images it uses
        self.assertEqual(1, len(saves))
        self.assertEqual(stack + ['hookrelay-newman:ci'], re.findall(r'hookrelay-[a-z]+:[a-z]+', saves[0]))
        for name, images in wanted.items():
            with self.subTest(job=name):
                self.assertEqual(1, len(loads[name]))
                self.assertIn('--expect "$IMAGE_IDS" --count 5', loads[name][0])
                self.assertEqual(sorted(images), sorted(re.findall(r'--image (\S+)', loads[name][0])))
                self.assertIn('IMAGE_IDS: ${{ needs.images.outputs.image_ids }}', job(name))
        self.assertEqual(5, workflow.count('python3 scripts/ci-images.py load'))

if __name__ == '__main__':
    unittest.main()
