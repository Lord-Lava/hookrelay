"""Unit tests for scripts/gradle-ci.sh, the HTTP 429 retry loop of the CI Gradle steps."""
import os
import subprocess
import tempfile
import unittest
from pathlib import Path

SCRIPT = Path(__file__).with_name('gradle-ci.sh')

# A stand-in for ./gradlew: it records its arguments and plays the outcomes listed in "plan" in turn
# ("429" fails with Maven Central's rate-limit message, "fail" fails otherwise, "ok" succeeds).
STUB = '''#!/usr/bin/env bash
echo "$*" >> calls
outcome=$(sed -n "$(($(wc -l < calls)))p" plan)
case "$outcome" in
  ok) echo "BUILD SUCCESSFUL"; exit 0 ;;
  429) echo "Could not GET 'https://repo.maven.apache.org/x.pom'. Received status code 429 from server: Too Many Requests"; exit 1 ;;
  *) echo "BUILD FAILED"; exit 3 ;;
esac
'''


class GradleCiTest(unittest.TestCase):

    def _run(self, outcomes, *arguments):
        with tempfile.TemporaryDirectory() as tmp:
            directory = Path(tmp)
            stub = directory / 'gradlew'
            stub.write_text(STUB)
            stub.chmod(0o755)
            (directory / 'plan').write_text('\n'.join(outcomes) + '\n')
            (directory / 'calls').touch()
            environment = dict(os.environ, HOOKRELAY_GRADLE_DIR=tmp, HOOKRELAY_GRADLE_RETRY_DELAY_SECONDS='0',
                               RUNNER_TEMP=tmp)
            result = subprocess.run(['bash', str(SCRIPT), *arguments], env=environment,
                                    capture_output=True, text=True, check=False, timeout=30)
            calls = (directory / 'calls').read_text().splitlines()
            log = (directory / 'gradle-test.log').read_text() if (directory / 'gradle-test.log').exists() else ''
            return result, calls, log

    def test_givenSuccessfulBuild_whenRun_thenOneAttemptWithNoDaemonAndLogWritten(self):
        # When
        result, calls, log = self._run(['ok'], 'gradle-test', 'clean', 'testShard1')

        # Then
        self.assertEqual(0, result.returncode)
        self.assertEqual(['--no-daemon clean testShard1'], calls)
        self.assertIn('BUILD SUCCESSFUL', log)

    def test_givenRateLimitedTwiceThenSuccess_whenRun_thenThreeAttemptsAndSuccess(self):
        # When
        result, calls, _ = self._run(['429', '429', 'ok'], 'gradle-test', 'check')

        # Then
        self.assertEqual(0, result.returncode)
        self.assertEqual(3, len(calls))
        self.assertIn('retrying in 0s (attempt 3/3)', result.stdout)

    def test_givenRateLimitedThreeTimes_whenRun_thenFailsAfterThreeAttempts(self):
        # When
        result, calls, _ = self._run(['429', '429', '429', 'ok'], 'gradle-test', 'check')

        # Then
        self.assertEqual(1, result.returncode)
        self.assertEqual(3, len(calls))
        self.assertIn('still received HTTP 429 after 3 attempts', result.stdout)

    def test_givenOtherFailure_whenRun_thenFailsWithoutRetry(self):
        # When
        result, calls, _ = self._run(['fail', 'ok'], 'gradle-test', 'check')

        # Then: pipefail reports Gradle's failure, not tee's success
        self.assertEqual(1, result.returncode)
        self.assertEqual(1, len(calls))

    def test_givenInvalidUsage_whenRun_thenUsageErrorWithoutGradle(self):
        for arguments in ([], ['gradle-test'], ['../escape', 'check']):
            with self.subTest(arguments=arguments):
                # When
                result, calls, _ = self._run(['ok'], *arguments)

                # Then
                self.assertEqual(2, result.returncode)
                self.assertEqual([], calls)


if __name__ == '__main__':
    unittest.main()
