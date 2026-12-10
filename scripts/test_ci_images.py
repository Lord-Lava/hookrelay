"""Unit tests for scripts/ci-images.py (the Verify workflow's hand-over of the images job's images).

A fake docker first on PATH stands in for the daemon: `image inspect` answers from a file of IDs,
`save` writes a marker for the image, `load` records what it received and can fail for one image.
gzip and gunzip are the real tools. Tests follow givenX_whenY_thenZ.
"""
import contextlib
import gzip
import importlib.util
import io
import json
import os
import tempfile
import unittest
from pathlib import Path

SCRIPT = Path(__file__).with_name('ci-images.py')
_spec = importlib.util.spec_from_file_location('ci_images', SCRIPT)
ci_images = importlib.util.module_from_spec(_spec)
_spec.loader.exec_module(ci_images)

ID_A = 'sha256:' + 'a' * 64
ID_B = 'sha256:' + 'b' * 64
ID_C = 'sha256:' + 'c' * 64
FAKE_DOCKER = r'''#!/usr/bin/env bash
state="$(dirname "$0")"
case "$1 $2" in
  "image inspect")
    line=$(grep -F -- "$5=" "$state/ids" | tail -n 1) || exit 1
    printf '%s\n' "${line#*=}" ;;
  "save "*)
    [ "$2" = "$(cat "$state/fail-save" 2>/dev/null)" ] && exit 3
    printf 'image:%s\n' "$2" ;;
  "load ")
    content=$(cat)
    printf '%s\n' "$content" >> "$state/loaded"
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
        status, out = self.run_main('load', '--dir', str(self.directory), '--expect', expected, '--count', '2')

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
        status, out = self.run_main('load', '--dir', str(self.directory), '--expect', expected, '--count', '2')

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
                status, out = self.run_main('load', '--dir', str(self.directory), '--expect', expected, '--count', count)

                # Then
                self.assertEqual(1, status)
                self.assertIn(message, out)
                self.assertFalse((self.bin / 'loaded').exists())

    def test_givenFailingDockerLoad_whenLoaded_thenFailureNamesTheImage(self):
        # Given
        expected = self.saved()
        (self.bin / 'fail-load').write_text('hookrelay-newman:ci')

        # When
        status, out = self.run_main('load', '--dir', str(self.directory), '--expect', expected, '--count', '2')

        # Then
        self.assertEqual(1, status)
        self.assertIn('hookrelay-newman:ci: gunzip exited 0, docker load exited 4', out)

    def test_givenMissingManifest_whenLoaded_thenRefused(self):
        # When
        status, out = self.run_main('load', '--dir', str(self.directory), '--expect', f'hookrelay-review:local={ID_A}',
                                    '--count', '1')

        # Then
        self.assertEqual(1, status)
        self.assertIn('images.json: unreadable', out)

    # ==================== WORKFLOW ====================

    def test_givenVerifyWorkflow_whenImageJobsRead_thenImagesSavesAllFiveAndEveryLoaderChecksAllFive(self):
        # Given
        workflow = (Path(__file__).resolve().parent.parent / '.github' / 'workflows' / 'verify.yml').read_text(
            encoding='utf-8')

        # When
        saves = [line for line in workflow.splitlines() if 'python3 scripts/ci-images.py save' in line]
        loads = [line for line in workflow.splitlines() if 'python3 scripts/ci-images.py load' in line]

        # Then: one save of the five images, and each of the five loading jobs checks five IDs
        self.assertEqual(1, len(saves))
        for image in ('hookrelay-review:local', 'hookrelay-postgres:local', 'hookrelay-keycloak:local',
                      'hookrelay-frontend:local', 'hookrelay-newman:ci'):
            self.assertIn(image, saves[0])
        self.assertEqual(4, len(loads))  # image-smoke, image-topology, image-scans, frontend-e2e (matrix)
        for line in loads:
            self.assertIn('--expect "$IMAGE_IDS" --count 5', line)
        self.assertEqual(4, workflow.count('IMAGE_IDS: ${{ needs.images.outputs.image_ids }}'))


if __name__ == '__main__':
    unittest.main()
