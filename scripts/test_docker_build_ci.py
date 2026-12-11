"""Unit tests for scripts/docker-build-ci.sh, the HTTP 429 retry of the release image build."""
import os
import subprocess
import tempfile
import unittest
from pathlib import Path

SCRIPT = Path(__file__).with_name('docker-build-ci.sh')

# A stand-in for docker: it records its arguments and plays the outcomes listed in "plan" in turn.
STUB = '''#!/usr/bin/env bash
echo "$*" >> "$(dirname "$0")/calls"
outcome=$(sed -n "$(($(wc -l < "$(dirname "$0")/calls")))p" "$(dirname "$0")/plan")
case "$outcome" in
  ok) echo "#20 naming to docker.io/library/hookrelay:test done"; exit 0 ;;
  429) echo "#16 41.65             > Could not get resource 'https://plugins.gradle.org/m2/org/springframework/spring-core/7.0.10/spring-core-7.0.10.pom'."
       echo "#16 41.65                > Could not GET 'https://repo.maven.apache.org/maven2/org/springframework/spring-core/7.0.10/spring-core-7.0.10.pom'."
       echo "#16 41.65                   > Received status code 429 from server: Too Many Requests"
       echo "ERROR: process \\"/bin/sh -c ./gradlew --no-daemon dependencies\\" did not complete successfully: exit code: 1"; exit 1 ;;
  stray429) echo "#9 0.512 notice: the test fixture logs: Received status code 429 from server: Too Many Requests"
            echo "ERROR: failed to solve: process \\"/bin/sh -c apt-get update\\" did not complete successfully: exit code: 100"; exit 4 ;;
  orphan429) echo "#16 4.1    > Received status code 429 from server: Too Many Requests"
             echo "#16 4.2 > Could not resolve all artifacts for configuration 'classpath'."
             echo "#16 4.3    > Received status code 429 from server: Too Many Requests"
             echo "ERROR: process \\"/bin/sh -c ./gradlew --no-daemon dependencies\\" did not complete successfully: exit code: 1"; exit 6 ;;
  verification) echo "#17 7.825 > Dependency verification failed for configuration 'classpath'"
                echo "#17 7.825   One artifact failed verification: spring-core-7.0.10.jar"; exit 1 ;;
  verification429) echo "#16 4.1 > Could not GET 'https://repo.maven.apache.org/maven2/x/x/1/x-1.pom'."
                   echo "#16 4.1    > Received status code 429 from server: Too Many Requests"
                   echo "> Dependency verification failed for configuration 'compileClasspath'"; exit 5 ;;
  *) echo "ERROR: failed to solve"; exit 3 ;;
esac
'''

# Records each requested wait instead of sleeping, so no test waits for real.
SLEEP_STUB = '''#!/usr/bin/env bash
echo "$1" >> "$(dirname "$0")/sleeps"
'''

NOMINAL = [30, 60]
TOTAL_BOUND = sum(delay + delay // 4 for delay in NOMINAL)


class DockerBuildCiTest(unittest.TestCase):

    def _run(self, outcomes, *arguments, delay_unit='30', seed='1'):
        """Returns (result, docker calls, log, requested waits in seconds)."""
        with tempfile.TemporaryDirectory() as tmp:
            directory = Path(tmp)
            for name, text in (('docker', STUB), ('sleep-stub', SLEEP_STUB)):
                (directory / name).write_text(text)
                (directory / name).chmod(0o755)
            (directory / 'plan').write_text('\n'.join(outcomes) + '\n')
            (directory / 'calls').touch()
            (directory / 'sleeps').touch()
            environment = dict(os.environ, HOOKRELAY_DOCKER=str(directory / 'docker'),
                               HOOKRELAY_DOCKER_BUILD_RETRY_DELAY_SECONDS=delay_unit,
                               HOOKRELAY_DOCKER_BUILD_RETRY_SEED=seed,
                               HOOKRELAY_DOCKER_BUILD_SLEEP=str(directory / 'sleep-stub'), RUNNER_TEMP=tmp)
            result = subprocess.run(['bash', str(SCRIPT), *arguments], env=environment,
                                    capture_output=True, text=True, check=False, timeout=30)
            calls = (directory / 'calls').read_text().splitlines()
            log_file = directory / 'image-test.log'
            log = log_file.read_text() if log_file.exists() else ''
            sleeps = [int(value) for value in (directory / 'sleeps').read_text().split()]
            return result, calls, log, sleeps

    # ==================== OUTCOME TESTS ====================

    def test_givenSuccessfulBuild_whenRun_thenOneAttemptWithPlainProgressAndLogWritten(self):
        # When
        result, calls, log, sleeps = self._run(['ok'], 'image-test', '-t', 'hookrelay:test', 'backend')

        # Then
        self.assertEqual(0, result.returncode)
        self.assertEqual(['build --progress=plain -t hookrelay:test backend'], calls)
        self.assertIn('naming to docker.io/library/hookrelay:test', log)
        self.assertEqual([], sleeps)

    def test_givenRateLimitedOnceThenSuccess_whenRun_thenTwoAttemptsAndSuccess(self):
        # When
        result, calls, _, sleeps = self._run(['429', 'ok'], 'image-test', 'backend')

        # Then
        self.assertEqual(0, result.returncode)
        self.assertEqual(2, len(calls))
        self.assertEqual(1, len(sleeps))
        self.assertIn(f'retrying in {sleeps[0]}s (attempt 2/3)', result.stdout)

    def test_givenRateLimitedOnEveryAttempt_whenRun_thenFailsAfterThreeAttemptsAndTwoWaits(self):
        # When
        result, calls, _, sleeps = self._run(['429'] * 4, 'image-test', 'backend')

        # Then
        self.assertEqual(1, result.returncode)
        self.assertEqual(3, len(calls))
        self.assertEqual(2, len(sleeps))
        self.assertIn('still received HTTP 429 on attempt 3 of 3 (exit 1)', result.stdout)

    # ==================== VERIFICATION IS NEVER RETRIED ====================

    def test_givenVerificationFailure_whenRun_thenFailsAtOnceWithDockersStatusWithoutRetry(self):
        for outcome, status in (('verification', 1), ('verification429', 5)):
            with self.subTest(outcome):
                # When: a tampered or unlisted artifact, alone or next to a rate-limited request
                result, calls, _, sleeps = self._run([outcome, 'ok'], 'image-test', 'backend')

                # Then
                self.assertEqual(status, result.returncode)
                self.assertEqual(1, len(calls))
                self.assertEqual([], sleeps)
                self.assertIn(f'failed dependency verification (exit {status}); not retried', result.stdout)

    def test_givenVerificationFailureAfterRateLimit_whenRun_thenStopsAtTheVerificationFailure(self):
        # When
        result, calls, _, sleeps = self._run(['429', 'verification', 'ok'], 'image-test', 'backend')

        # Then
        self.assertEqual(1, result.returncode)
        self.assertEqual(2, len(calls))
        self.assertEqual(1, len(sleeps))
        self.assertIn('failed dependency verification (exit 1); not retried', result.stdout)

    def test_givenOtherFailure_whenRun_thenFailsWithDockersStatusWithoutRetry(self):
        # When
        result, calls, _, sleeps = self._run(['fail', 'ok'], 'image-test', 'backend')

        # Then: docker's own status, not tee's success
        self.assertEqual(3, result.returncode)
        self.assertEqual(1, len(calls))
        self.assertEqual([], sleeps)

    def test_givenStray429TextInAnUnrelatedFailure_whenRun_thenFailsWithDockersStatusWithoutRetry(self):
        # When: the 429 text without Gradle's "Could not GET" line before it
        result, calls, _, sleeps = self._run(['stray429', 'ok'], 'image-test', 'backend')

        # Then
        self.assertEqual(4, result.returncode)
        self.assertEqual(1, len(calls))
        self.assertEqual([], sleeps)
        self.assertNotIn('HTTP 429', result.stdout.replace('Received status code 429', ''))

    def test_givenGradle429LineNotDirectlyAfterACouldNotGetLine_whenRun_thenFailsWithDockersStatusWithoutRetry(self):
        # When: Gradle's exact 429 line, once as the log's first line and once after an unrelated line
        result, calls, _, sleeps = self._run(['orphan429', 'ok'], 'image-test', 'backend')

        # Then: only a 429 directly after a "Could not GET" line is a rate limit worth retrying
        self.assertEqual(6, result.returncode)
        self.assertEqual(1, len(calls))
        self.assertEqual([], sleeps)

    # ==================== SCHEDULE TESTS ====================

    def test_givenAnySeed_whenRateLimitedThroughout_thenEachWaitWithinItsJitterBandAndTotalBounded(self):
        for seed in range(1, 13):
            with self.subTest(seed=seed):
                # When
                _, _, _, sleeps = self._run(['429'] * 3, 'image-test', 'backend', seed=str(seed))

                # Then: 30 and 60 s, each at most a quarter off, at most 112 s in all
                self.assertEqual(2, len(sleeps))
                for wait, nominal in zip(sleeps, NOMINAL):
                    self.assertGreaterEqual(wait, nominal - nominal // 4)
                    self.assertLessEqual(wait, nominal + nominal // 4)
                self.assertLessEqual(sum(sleeps), TOTAL_BOUND)
        self.assertEqual(112, TOTAL_BOUND)

    # ==================== USAGE TESTS ====================

    def test_givenInvalidUsage_whenRun_thenUsageErrorWithoutDocker(self):
        cases = {
            'no arguments': ([], '30'),
            'no docker argument': (['image-test'], '30'),
            'log name with a path': (['../escape', 'backend'], '30'),
            'delay unit not a whole number': (['image-test', 'backend'], '1.5'),
        }
        for case, (arguments, delay_unit) in cases.items():
            with self.subTest(case):
                # When
                result, calls, _, _ = self._run(['ok'], *arguments, delay_unit=delay_unit)

                # Then
                self.assertEqual(2, result.returncode)
                self.assertEqual([], calls)


if __name__ == '__main__':
    unittest.main()
