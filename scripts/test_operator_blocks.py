"""Tests of the command blocks of the staging procedures and of the runbooks that they use.

A block may reach a host as a script instead of being pasted. `docker compose exec -T` forwards standard
input, so a command that uses it consumes the rest of a script piped to `bash -s` (deployment of
2026-12-13, load trial of 2026-12-28). Every such command in these blocks therefore names its input. The
helpers and the documented run_block function run here against fakes. No Docker, no network.
"""
import os
import re
import shlex
import subprocess
import tempfile
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
DEPLOYMENT = ROOT / 'docs' / 'operations' / 'staging-deployment.md'
DEPLOY_SCRIPT = ROOT / 'deploy' / 'bin' / 'deploy.sh'
DOCUMENTS = (DEPLOYMENT, ROOT / 'docs' / 'operations' / 'staging-game-day.md',
             ROOT / 'docs' / 'operations' / 'staging-load-trial.md',
             ROOT / 'docs' / 'runbooks' / 'keycloak-operations.md', ROOT / 'docs' / 'identity-operations.md')
FORWARDS_INPUT = re.compile(r'\bexec -T\b|(?<![\w-])/?(?:[\w-]+/)*(?:deploy/bin/deploy|scripts/backup/pgbackrest|'
                            r'scripts/backup/restore-(?:point|host|drill))\.sh\b|\bhost-state\.py run-overdue\b')
NAMES_ITS_INPUT = re.compile(r'</dev/null|<<|(?<!<)< [\w"/$]|\| *(?:compose|dc) exec -T')
NO_COMMAND = re.compile(r'(?s)\s*(?:#|echo )|.*(?:\[ -x |docker volume ls )')


def blocks(document):
    """(line number, text) of every fenced shell block."""
    text = document.read_text(encoding='utf-8')
    for match in re.finditer(r'^( *)```(?:bash|shell)\n(.*?)^\1```', text, re.S | re.M):
        yield text.count('\n', 0, match.start(2)) + 1, match.group(2)


def commands(block):
    """(offset, command): continued lines joined, and a quoted node program up to its closing quote."""
    lines = block.splitlines()
    index = 0
    while index < len(lines):
        first, command = index, lines[index]
        if command.endswith("node -e '"):
            while index + 1 < len(lines):
                index += 1
                command += '\n' + lines[index]
                if "'" in lines[index]:
                    break
        while command.endswith('\\') and index + 1 < len(lines):
            index += 1
            command += '\n' + lines[index]
        yield first, command
        index += 1


def documented(name):
    """A shell function of staging-deployment.md, section 2."""
    text = DEPLOYMENT.read_text(encoding='utf-8')
    match = re.search(rf'^  {name}\(\) \{{.*?(?:^  \}}|\}}(?=   #|$))', text, re.S | re.M)
    if match is None:
        raise AssertionError(f'{DEPLOYMENT.name} has no function {name}')
    return match.group(0)


class OperatorBlocksTest(unittest.TestCase):

    def test_givenBlocks_whenCommandForwardsStandardInput_thenItNamesItsInput(self):
        found = 0
        for document in DOCUMENTS:
            for start, block in blocks(document):
                for offset, command in commands(block):
                    if not FORWARDS_INPUT.search(command) or NO_COMMAND.match(command):
                        continue
                    if re.match(r'\s*else compose exec -T postgres psql ', command):
                        continue  # psql_app without arguments: it runs the SQL of its input
                    found += 1
                    with self.subTest(document=document.name, line=start + offset):
                        self.assertRegex(command, NAMES_ITS_INPUT)
        self.assertGreater(found, 40)

    def test_givenHelpersInScriptPipedToBash_whenRun_thenTheLinesAfterThemStillRun(self):
        for name, call in (('prom', 'prom /x'), ('am', 'am /x'), ('mgmt', 'mgmt /x'), ('psql_app', 'psql_app -c "SELECT 1"')):
            with self.subTest(helper=name):
                # Given a compose that reads its standard input
                script = f'compose() {{ cat >/dev/null; }}\n{documented(name)}\n{call}\necho AFTER\n'

                # When
                result = subprocess.run(['bash', '-s'], input=script, capture_output=True, text=True, timeout=30, check=False)

                # Then
                self.assertEqual('AFTER\n', result.stdout, result.stderr)

    def test_givenSqlOnStandardInput_whenPsqlAppHasNoArguments_thenTheSqlReachesPsql(self):
        # Given
        script = f"compose() {{ cat; }}\n{documented('psql_app')}\npsql_app <<'SQL'\nSELECT 1;\nSQL\necho AFTER\n"

        # When
        result = subprocess.run(['bash', '-s'], input=script, capture_output=True, text=True, timeout=30, check=False)

        # Then
        self.assertEqual('SELECT 1;\nAFTER\n', result.stdout, result.stderr)

    def test_givenBlockWithDrainingCommand_whenRunBlock_thenItRunsToItsEnd(self):
        with tempfile.TemporaryDirectory() as directory:
            # Given an ssh that runs its command here, and a sudo that only drops its option
            fakes = 'ssh() { shift; bash -c "sudo() { shift; \\"\\$@\\"; }; $1"; }\n'
            block = Path(directory) / 'block.sh'
            block.write_text('echo "BEFORE it\'s"\ncat\necho "block complete"\n')

            # When
            result = subprocess.run(['bash', '-c', f'{fakes}{documented("run_block")}\nrun_block hr-staging < "$1"', 'test', str(block)],
                                    capture_output=True, text=True, timeout=30, check=False)

        # Then
        self.assertEqual("BEFORE it's\nblock complete\n", result.stdout, result.stderr)

    def test_givenDeployScriptInScriptPipedToBash_whenRun_thenTheLinesAfterItStillRun(self):
        with tempfile.TemporaryDirectory() as directory:
            # Given a root user, a python3 that reads its standard input and a deployment lock that is held
            for name, body in (('id', 'echo 0'), ('python3', 'cat >/dev/null'), ('flock', 'exit 1')):
                fake = Path(directory) / name
                fake.write_text(f'#!/bin/sh\n{body}\n')
                fake.chmod(0o755)

            # When
            result = subprocess.run(['bash', '-s'], input=f'bash {shlex.quote(str(DEPLOY_SCRIPT))} --check\necho AFTER\n',
                                    capture_output=True, text=True, timeout=30, check=False,
                                    env={'PATH': f'{directory}:{os.environ["PATH"]}'})

        # Then
        self.assertIn('another deployment is running', result.stderr)
        self.assertEqual('AFTER\n', result.stdout)

    def test_givenCreateUsers_whenDocumented_thenItSetsTheNamesAndUsesTheRunbooksConfiguration(self):
        section = DEPLOYMENT.read_text(encoding='utf-8').split('\n## 15. ')[1].split('\n## 16. ')[0]
        block = next(text for _, text in blocks(DEPLOYMENT) if 'create users' in text)
        self.assertIn(block.splitlines()[0], section)
        self.assertIn('kc=/tmp/kcadm.config\n', block)
        self.assertRegex(block, r'-s firstName=\S+ -s "lastName=\$u"')


if __name__ == '__main__':
    unittest.main()
