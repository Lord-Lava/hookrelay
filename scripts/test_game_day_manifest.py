"""The SHA-256 manifest of scripts/game-day/ (staging-game-day.md, section 1, Delegated conductor (P11),
item 3, "Reviewed before the run": the evidence file records the scripts' SHA-256, and a script
changed during the run is a changed step). The manifest must list exactly the directory's files with
their current digests, in `sha256sum -c` format; regenerate it in a reviewed change with:
  (cd scripts/game-day && find . -type f ! -name SHA256SUMS | sed 's|^\\./||' | LC_ALL=C sort | xargs sha256sum > SHA256SUMS)
"""
import hashlib
import importlib.util
import re
import shutil
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

GAME_DAY = Path(__file__).resolve().parent / 'game-day'


class GdManifestTest(unittest.TestCase):

    def test_givenManifest_whenCompared_thenListsEveryFileWithItsDigest(self):
        # Given
        lines = (GAME_DAY / 'SHA256SUMS').read_text().splitlines()
        listed = {}
        for line in lines:
            match = re.fullmatch(r'([0-9a-f]{64})  ([A-Za-z0-9._/-]+)', line)
            self.assertIsNotNone(match, 'every line is "<sha256>  <path>"')
            listed[match.group(2)] = match.group(1)

        # When
        actual = {str(path.relative_to(GAME_DAY)): hashlib.sha256(path.read_bytes()).hexdigest()
                  for path in GAME_DAY.rglob('*') if path.is_file() and path.name != 'SHA256SUMS'
                  and '__pycache__' not in path.parts}

        # Then
        self.assertEqual(sorted(listed), sorted(actual), 'the manifest lists exactly the files of scripts/game-day')
        stale = sorted(name for name in actual if listed.get(name) != actual[name])
        self.assertEqual(stale, [], 'regenerate scripts/game-day/SHA256SUMS (module docstring)')
        self.assertEqual([line.split('  ')[1] for line in lines], sorted(listed), 'sorted by path')


def _load(name, path):
    sys.path.insert(0, str(GAME_DAY))
    sys.dont_write_bytecode = True
    spec = importlib.util.spec_from_file_location(name, path)
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


@unittest.skipUnless(shutil.which('shellcheck'), 'shellcheck is not installed')
class GdRemoteScriptsShellcheckTest(unittest.TestCase):
    """The bash scripts that gd-values.py and gd-keycloak.py run on the hosts, as the hosts get them
    (gdlib.ssh's guard first), pass ShellCheck."""

    def test_givenRemoteScripts_whenShellchecked_thenNoFinding(self):
        # Given
        values = _load('gd_values_sc', GAME_DAY / 'gd-values.py')
        keycloak = _load('gd_keycloak_sc', GAME_DAY / 'gd-keycloak.py')
        scripts = {
            'push-key': values.PUSH_KEY.format(dir=values.RECEIVER, t='a'),
            'push-secret': values.PUSH_SECRET.format(dir=values.RECEIVER, name='a-dlq'),
            'push-cookie': values.PUSH_COOKIE.format(dir=values.RECEIVER),
            'kc-create': keycloak.CREATE, 'kc-configure': keycloak.CONFIGURE, 'kc-delete': keycloak.DELETE,
            'kc-kcadm': keycloak.PRELUDE + 'trap remove_config EXIT\nsign_in\nkcadm get users -r master\n',
        }
        with tempfile.TemporaryDirectory() as directory:
            paths = []
            for name, body in scripts.items():
                path = Path(directory) / f'{name}.sh'
                path.write_text('#!/bin/bash\nset -euo pipefail; test "$(uname -n)" = hr-staging || exit 96\n' + body)
                paths.append(str(path))

            # When
            result = subprocess.run(['shellcheck', '--shell=bash', *paths], capture_output=True, text=True, check=False)

        # Then
        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)


if __name__ == '__main__':
    unittest.main()
