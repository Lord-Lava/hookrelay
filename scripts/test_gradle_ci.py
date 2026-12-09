"""Unit tests for scripts/gradle-ci.sh, the transient HTTP retry loop of the CI Gradle steps."""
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
  nvd503) echo "org.owasp.dependencycheck.data.update.exception.UpdateException: io.github.jeremylong.openvulnerability.client.nvd.NvdApiException: NVD Returned Status Code: 503"; exit 1 ;;
  nvd429) echo "io.github.jeremylong.openvulnerability.client.nvd.NvdApiException: NVD Returned Status Code: 429"; exit 1 ;;
  nvd_retry_exceeded) echo "io.github.jeremylong.openvulnerability.client.nvd.NvdApiRetryExceededException: NVD Update Failed: attempted to retrieve data from the NVD unsuccessfully five times."; exit 1 ;;
  nvd403) echo "io.github.jeremylong.openvulnerability.client.nvd.NvdApiException: NVD Returned Status Code: 403"; exit 1 ;;
  *) echo "BUILD FAILED"; exit 3 ;;
esac
'''

# Records each requested wait instead of sleeping, so no test waits for real.
SLEEP_STUB = '''#!/usr/bin/env bash
echo "$1" >> "$(dirname "$0")/sleeps"
'''

# The documented schedule for the default unit of 10 s: nominal delays and their quarter jitter.
NOMINAL = [10, 20, 40, 80]
TOTAL_BOUND = sum(delay + delay // 4 for delay in NOMINAL)


class GradleCiTest(unittest.TestCase):

    def _run(self, outcomes, *arguments, delay_unit='10', seed='1'):
        """Returns (result, gradlew calls, log, requested waits in seconds)."""
        with tempfile.TemporaryDirectory() as tmp:
            directory = Path(tmp)
            for name, text in (('gradlew', STUB), ('sleep-stub', SLEEP_STUB)):
                (directory / name).write_text(text)
                (directory / name).chmod(0o755)
            (directory / 'plan').write_text('\n'.join(outcomes) + '\n')
            (directory / 'calls').touch()
            (directory / 'sleeps').touch()
            environment = dict(os.environ, HOOKRELAY_GRADLE_DIR=tmp, HOOKRELAY_GRADLE_RETRY_DELAY_SECONDS=delay_unit,
                               HOOKRELAY_GRADLE_RETRY_SEED=seed, HOOKRELAY_GRADLE_SLEEP=str(directory / 'sleep-stub'),
                               RUNNER_TEMP=tmp)
            result = subprocess.run(['bash', str(SCRIPT), *arguments], env=environment,
                                    capture_output=True, text=True, check=False, timeout=30)
            calls = (directory / 'calls').read_text().splitlines()
            log_file = directory / 'gradle-test.log'
            log = log_file.read_text() if log_file.exists() else ''
            sleeps = [int(value) for value in (directory / 'sleeps').read_text().split()]
            return result, calls, log, sleeps

    # ==================== OUTCOME TESTS ====================

    def test_givenSuccessfulBuild_whenRun_thenOneAttemptWithNoDaemonAndLogWritten(self):
        # When
        result, calls, log, sleeps = self._run(['ok'], 'gradle-test', 'clean', 'testShard1')

        # Then
        self.assertEqual(0, result.returncode)
        self.assertEqual(['--no-daemon clean testShard1'], calls)
        self.assertIn('BUILD SUCCESSFUL', log)
        self.assertEqual([], sleeps)

    def test_givenRateLimitedTwiceThenSuccess_whenRun_thenThreeAttemptsAndSuccess(self):
        # When
        result, calls, _, sleeps = self._run(['429', '429', 'ok'], 'gradle-test', 'check')

        # Then
        self.assertEqual(0, result.returncode)
        self.assertEqual(3, len(calls))
        self.assertEqual(2, len(sleeps))
        self.assertIn(f'retrying in {sleeps[1]}s (attempt 3/5)', result.stdout)

    def test_givenRateLimitedOnEveryAttempt_whenRun_thenFailsAfterFiveAttemptsAndFourWaits(self):
        # When
        result, calls, _, sleeps = self._run(['429'] * 6, 'gradle-test', 'check')

        # Then
        self.assertEqual(1, result.returncode)
        self.assertEqual(5, len(calls))
        self.assertEqual(4, len(sleeps))
        self.assertIn('still received HTTP 429 after 5 attempts', result.stdout)

    def test_givenOtherFailure_whenRun_thenFailsWithoutRetry(self):
        # When
        result, calls, _, sleeps = self._run(['fail', 'ok'], 'gradle-test', 'check')

        # Then: pipefail reports Gradle's failure, not tee's success
        self.assertEqual(1, result.returncode)
        self.assertEqual(1, len(calls))
        self.assertEqual([], sleeps)

    def test_givenOtherFailureAfterRateLimit_whenRun_thenStopsAtTheOtherFailure(self):
        # When
        result, calls, _, sleeps = self._run(['429', 'fail', 'ok'], 'gradle-test', 'check')

        # Then
        self.assertEqual(1, result.returncode)
        self.assertEqual(2, len(calls))
        self.assertEqual(1, len(sleeps))

    # ==================== SCHEDULE TESTS ====================

    def test_givenAnySeed_whenRateLimitedThroughout_thenEachWaitWithinItsJitterBandAndTotalBounded(self):
        for seed in range(1, 13):
            with self.subTest(seed=seed):
                # When
                _, _, _, sleeps = self._run(['429'] * 5, 'gradle-test', 'check', seed=str(seed))

                # Then: 10, 20, 40, 80 s, each at most a quarter off, at most 187 s in all
                self.assertEqual(4, len(sleeps))
                for wait, nominal in zip(sleeps, NOMINAL):
                    self.assertGreaterEqual(wait, nominal - nominal // 4)
                    self.assertLessEqual(wait, nominal + nominal // 4)
                self.assertLessEqual(sum(sleeps), TOTAL_BOUND)
        self.assertEqual(187, TOTAL_BOUND)

    def test_givenDifferentSeeds_whenRateLimited_thenJitterSpreadsTheWaits(self):
        # When
        schedules = {tuple(self._run(['429'] * 5, 'gradle-test', 'check', seed=str(seed))[3])
                     for seed in range(1, 6)}

        # Then: jobs retrying at the same moment do not all wait the same time
        self.assertGreater(len(schedules), 1)

    def test_givenSameSeed_whenRunTwice_thenSameSchedule(self):
        # When
        first = self._run(['429'] * 5, 'gradle-test', 'check', seed='7')[3]
        second = self._run(['429'] * 5, 'gradle-test', 'check', seed='7')[3]

        # Then
        self.assertEqual(first, second)

    def test_givenTransientNvdErrorsThenSuccess_whenRun_thenRetriesAndSucceeds(self):
        # When: transient NVD 503, 429, and NvdApiRetryExceededException recover on attempt 4
        result, calls, _, sleeps = self._run(
            ['nvd503', 'nvd429', 'nvd_retry_exceeded', 'ok'], 'gradle-test', 'dependencyCheckAnalyze')

        # Then
        self.assertEqual(0, result.returncode)
        self.assertEqual(4, len(calls))
        self.assertEqual(3, len(sleeps))
        self.assertIn('Transient NVD API HTTP error; retrying in', result.stdout)

    def test_givenPersistentNvd503_whenRun_thenFailsAfterFiveAttempts(self):
        # When
        result, calls, _, sleeps = self._run(['nvd503'] * 6, 'gradle-test', 'dependencyCheckUpdate')

        # Then
        self.assertEqual(1, result.returncode)
        self.assertEqual(5, len(calls))
        self.assertEqual(4, len(sleeps))
        self.assertIn('Transient NVD API HTTP error persisted after 5 attempts', result.stdout)

    def test_givenNvd403InvalidKey_whenRun_thenFailsImmediatelyWithoutRetry(self):
        # When
        result, calls, _, sleeps = self._run(['nvd403', 'ok'], 'gradle-test', 'dependencyCheckAnalyze')

        # Then: non-transient 403/404 auth errors fail closed on the first attempt
        self.assertEqual(1, result.returncode)
        self.assertEqual(1, len(calls))
        self.assertEqual([], sleeps)

    # ==================== USAGE TESTS ====================

    def test_givenInvalidUsage_whenRun_thenUsageErrorWithoutGradle(self):
        cases = {
            'no arguments': ([], '10'),
            'no Gradle argument': (['gradle-test'], '10'),
            'log name with a path': (['../escape', 'check'], '10'),
            'delay unit not a whole number': (['gradle-test', 'check'], '1.5'),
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
