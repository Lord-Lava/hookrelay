"""The test base of the scripts/game-day/ tests: a private run directory per test, synthetic sentinel
values, and a runner that asserts on every run that no sentinel (or a derived form of one) reached the
script's standard output or standard error. Assertions name the value, never show it."""
import importlib.util
import os
import secrets
import string
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[3]
GAME_DAY = ROOT / 'scripts' / 'game-day'
sys.path.insert(0, str(GAME_DAY))
sys.dont_write_bytecode = True
import gdlib  # noqa: E402  (scripts/game-day/gdlib.py)


def load(name, path):
    spec = importlib.util.spec_from_file_location(name, path)
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


fakes = load('gd_fakes', Path(__file__).with_name('fakes.py'))
ALNUM = string.ascii_letters + string.digits


def token(length, alphabet=ALNUM):
    return ''.join(secrets.choice(alphabet) for _ in range(length))


def api_key():
    return f'hr_live_{token(12)}_{token(43, ALNUM + "_-")}'


def signing_secret():
    return 'whsec_' + token(43, ALNUM + '+/') + '='


class GameDayCase(unittest.TestCase):
    maxDiff = None

    def setUp(self):
        self._tmp = tempfile.TemporaryDirectory()
        self.tmp = Path(self._tmp.name)
        self.addCleanup(self._tmp.cleanup)
        self.home = self.tmp / 'home'
        self.home.mkdir()
        self.root = self.home / 'hookrelay-gameday'
        self.values = self.root / 'values'
        self.sentinels = {}
        self.env = {key: value for key, value in os.environ.items()
                    if key not in ('GD_ROOT', 'GD_VALUES', 'SSL_CERT_FILE', 'SSL_CERT_DIR')}
        self.env.update(HOME=str(self.home), PYTHONDONTWRITEBYTECODE='1', LC_ALL='C.UTF-8')

    def init_values(self):
        os.makedirs(self.values, mode=0o700)
        os.chmod(self.root, 0o700)
        os.chmod(self.values, 0o700)

    def put(self, name, value, mode=0o600):
        """A synthetic value file, as the maintainer or an earlier step would have written it."""
        path = self.values / name
        descriptor = os.open(path, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, mode)
        with os.fdopen(descriptor, 'w') as handle:
            handle.write(value)
        os.chmod(path, mode)
        self.sentinels[name] = value
        return value

    def remember(self, name, value):
        self.sentinels[name] = value
        return value

    def run_script(self, script, *args, input='', env=None, timeout=120):
        result = subprocess.run([sys.executable, str(GAME_DAY / script), *args], input=input, text=True,
                                capture_output=True, env=dict(self.env, **(env or {})), timeout=timeout, cwd=self.tmp)
        self.assertQuiet(result)
        return result

    def assertQuiet(self, result):
        output = (result.stdout or '') + (result.stderr or '')
        for name, value in self.sentinels.items():
            for form in gdlib.derived(name, value) | {value}:
                if len(form) >= 6:
                    self.assertFalse(form in output, f'a form of sentinel {name} appeared in the output')

    def assertPrivateFile(self, path):
        info = os.lstat(path)
        self.assertEqual(oct(info.st_mode & 0o777), oct(0o600), f'{Path(path).name} mode')
        self.assertEqual(info.st_uid, os.geteuid())

    def read(self, path):
        return Path(path).read_text()
