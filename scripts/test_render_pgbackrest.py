"""Tests of deploy/postgres/render-pgbackrest.sh's repository path rule (maintainer decision of 2026-12-09).

The script refuses a bad HOOKRELAY_PGBACKREST_REPO_PATH before it writes anything, so the refusals
run on the host: a posix repository, a synthetic cipher passphrase in a temporary secrets directory
and a configuration path in a temporary directory. A valid path gets past the rule and then needs
the image's /run/pgbackrest; scripts/verify-postgres-image.py renders it inside the built image
(check pgbackrest-repo-path). No Docker.
"""
import os
import secrets
import subprocess
import tempfile
import unittest
from pathlib import Path

SCRIPT = Path(__file__).resolve().parent.parent / 'deploy' / 'postgres' / 'render-pgbackrest.sh'


def render(path):
    """Runs the script with path as HOOKRELAY_PGBACKREST_REPO_PATH (None: unset); returns the
    completed process and whether a configuration (or its temporary file) was written."""
    with tempfile.TemporaryDirectory() as temporary:
        directory = Path(temporary)
        secrets_dir = directory / 'secrets'
        secrets_dir.mkdir()
        (secrets_dir / 'pgbackrest-repo1-cipher-pass').write_text(secrets.token_urlsafe(48) + '\n')
        config_dir = directory / 'config'
        environment = {'PATH': os.environ['PATH'], 'HOOKRELAY_SECRETS_PATH': str(secrets_dir),
                       'HOOKRELAY_PGBACKREST_REPO_TYPE': 'posix',
                       'PGBACKREST_CONFIG': str(config_dir / 'pgbackrest.conf')}
        if path is not None:
            environment['HOOKRELAY_PGBACKREST_REPO_PATH'] = path
        result = subprocess.run(['bash', str(SCRIPT)], env=environment, capture_output=True, text=True,
                                timeout=60, check=False)
        written = config_dir.exists() and any(config_dir.iterdir())
        return result, written


class RenderPgbackrestRepositoryPathTest(unittest.TestCase):

    # ==================== REFUSED PATHS ====================

    def test_givenInvalidRepositoryPath_whenRendered_thenRefusedBeforeAnythingIsWritten(self):
        cases = {'hookrelay': 'relative', '/': 'the root', '/hookrelay/': 'trailing slash',
                 '/hookrelay/../x': 'a .. segment', '/hookrelay/./x': 'a . segment', '/a//b': 'an empty segment',
                 '/' + 'a' * 101: 'too long', '/hook relay': 'a space', '/hook$relay': 'a dollar sign',
                 '/hookrelay\nrepo1-cipher-type=none': 'a line break that would add a setting'}
        for path, label in cases.items():
            with self.subTest(label):
                # Given / When
                result, written = render(path)

                # Then
                self.assertEqual(1, result.returncode, label)
                self.assertIn('render-pgbackrest: HOOKRELAY_PGBACKREST_REPO_PATH', result.stderr)
                self.assertFalse(written, label)

    # ==================== ACCEPTED PATHS ====================

    def test_givenValidOrNoRepositoryPath_whenRendered_thenThePathRuleAccepts(self):
        for path in (None, '', '/var/lib/pgbackrest', '/hookrelay-202612', '/hookrelay/beta.2026-12', '/' + 'a' * 100):
            with self.subTest(path=path):
                # Given / When: past the rule the script needs the image's /run/pgbackrest, which the
                # host may lack; only the rule's verdict is asserted here
                result, _ = render(path)

                # Then
                self.assertNotIn('HOOKRELAY_PGBACKREST_REPO_PATH', result.stderr)


if __name__ == '__main__':
    unittest.main()
