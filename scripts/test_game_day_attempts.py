"""Tests of the attempt analysis of docs/operations/staging-game-day.md, section 3 (gd-attempts.py).

The test runs the documented script itself, extracted from the document's heredoc, on synthetic
exports: the D-04 gap check of GD-3's phase a by retry step, and decision C5a's phase-a records
(the starts per second of the failing endpoint and of its project, and each retry's due time from
the backend's "Delivery attempt finished" lines, its lateness and the attribution of a gap outside
D-04). No identifier, key or payload of a real run is used.
"""
import csv
import json
import re
import subprocess
import sys
import tempfile
import unittest
from datetime import datetime, timedelta, timezone
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
GAME_DAY = ROOT / 'docs' / 'operations' / 'staging-game-day.md'
HEREDOC = re.compile(r'^cat > "\$GD_DIR/gd-attempts\.py" <<\'PY\'\n(.*?)^PY$', re.S | re.M)
EXPORT = re.compile(r'^export_window\(\) \{.*?^\}$', re.S | re.M)
COLUMNS = ['delivery_id', 'endpoint_id', 'attempt_number', 'cycle_number', 'started_at', 'completed_at',
           'outcome', 'error_code', 'http_status', 'project_id']
T0 = datetime(2026, 12, 20, 10, 0, 0, tzinfo=timezone.utc)
PHASE_B = T0 + timedelta(seconds=600)
HOT, OTHER, HEALTHY = 'endpoint-a1', 'endpoint-a-other', 'endpoint-b1'
PROJECT_A, PROJECT_B = 'project-a', 'project-b'


def utc(offset_seconds):
    """T0 plus the offset, as the export writes it (microseconds, Z)."""
    return (T0 + timedelta(seconds=offset_seconds)).strftime('%Y-%m-%dT%H:%M:%S.%fZ')


def script_text():
    match = HEREDOC.search(GAME_DAY.read_text(encoding='utf-8'))
    if match is None:
        raise AssertionError(f'{GAME_DAY.name} has no gd-attempts.py heredoc any more')
    return match.group(1)


class Export:
    """Synthetic attempt rows and backend log lines."""

    def __init__(self):
        self.rows, self.log = [], []

    def attempt(self, delivery, number, start, *, endpoint=HOT, project=PROJECT_A, cycle=0, duration=0.005,
                outcome='RETRYABLE_FAILURE', due_next=None, logged=True):
        self.rows.append({'delivery_id': delivery, 'endpoint_id': endpoint, 'attempt_number': str(number),
                          'cycle_number': str(cycle), 'started_at': utc(start), 'completed_at': utc(start + duration),
                          'outcome': outcome, 'error_code': 'HTTP_5XX' if outcome != 'SUCCEEDED' else '',
                          'http_status': '503' if outcome != 'SUCCEEDED' else '204', 'project_id': project})
        if logged:
            line = {'@timestamp': utc(start + duration), 'log': {'level': 'INFO', 'logger': 'com.hookrelay.delivery.application.DeliveryWorker'},
                    'message': 'Delivery attempt finished', 'projectId': project, 'deliveryId': delivery, 'endpointId': endpoint,
                    'attempt': str(number), 'cycle': str(cycle), 'outcome': outcome,
                    'status': 'RETRY_SCHEDULED' if due_next is not None else 'DELIVERED'}
            if due_next is not None:
                line['nextAttemptAt'] = utc(due_next)
            self.log.append(json.dumps(line))
        return self

    def fill(self, start, count, span):
        """count single successful attempts of other a1 deliveries, evenly in [start, start + span)."""
        for index in range(count):
            self.attempt(f'fill-{start}-{index}', 1, start + index * span / count, outcome='SUCCEEDED', logged=False)
        return self

    def retries(self, delivery, *starts, due=None):
        """Attempts 1..n of one cycle at the given offsets; due[k] is attempt k+1's due time."""
        due = due or {}
        for index, start in enumerate(starts):
            self.attempt(delivery, index + 1, start, due_next=due.get(index + 1))
        return self


def full_phase(export):
    """2,100 cycles of four attempts within D-04's three steps, each retry 0.1 s after its due time, and
    a backend log that begins at T0: every step above its floor (2,000, 1,800 and 600)."""
    export.log.append(json.dumps({'@timestamp': utc(0.5), 'message': 'Delivery claim'}))
    for index in range(2100):
        first = 0.1 * index
        starts = (first, first + 10, first + 70, first + 370)
        export.retries(f'd-full-{index}', *starts, due={n: starts[n] - 0.1 for n in (1, 2, 3)})
    return export


class GameDayAttemptsTest(unittest.TestCase):
    def setUp(self):
        self.directory = tempfile.TemporaryDirectory()
        self.addCleanup(self.directory.cleanup)
        self.path = Path(self.directory.name)
        (self.path / 'gd-attempts.py').write_text(script_text(), encoding='utf-8')

    def analyse(self, export, *args, columns=COLUMNS, expect_exit=0):
        with open(self.path / 'attempts.csv', 'w', newline='', encoding='utf-8') as handle:
            writer = csv.DictWriter(handle, fieldnames=columns, extrasaction='ignore')
            writer.writeheader()
            writer.writerows(export.rows)
        (self.path / 'backend.log').write_text('not json\n' + '\n'.join(export.log) + '\n', encoding='utf-8')
        result = subprocess.run([sys.executable, str(self.path / 'gd-attempts.py'), str(self.path / 'attempts.csv'), *args],
                                capture_output=True, text=True, timeout=60, check=False)
        self.assertEqual(expect_exit, result.returncode, result.stderr)
        return json.loads(result.stdout) if expect_exit == 0 else result

    def phase_a(self, export, limit='20'):
        return self.analyse(export, HOT, utc(600), utc(0), str(self.path / 'backend.log'), limit)

    # ==================== D-04 GAP CHECK ====================

    def test_givenPhaseAGapsOfThreeSteps_whenAnalysed_thenCountsWithinAndOutsideByStep(self):
        # Given one cycle within all three steps and one whose first gap is outside step 1
        export = Export().retries('d-ok', 1, 11, 71, 500).retries('d-late', 2, 18)

        # When the D-04 check runs for phase a
        result = self.analyse(export, HOT, utc(600))

        # Then the totals are unchanged and the counts are split by retry step
        self.assertEqual(3, result['d04_gaps_within'])
        self.assertEqual(1, result['d04_gaps_outside_count'])
        self.assertEqual({'1': {'within': 1, 'outside': 1}, '2': {'within': 1, 'outside': 0},
                          '3': {'within': 1, 'outside': 0}}, result['d04_gaps_by_step'])

    def test_givenGameDayTwoExportWithoutProjectColumn_whenGapCheckOnly_thenStillAnalysed(self):
        # Given an export of game day 2's columns (no project_id)
        export = Export().retries('d-ok', 1, 11)

        # When only the D-04 check is asked for
        result = self.analyse(export, HOT, utc(600), columns=COLUMNS[:-1])

        # Then it runs as before
        self.assertEqual(1, result['d04_gaps_within'])
        self.assertNotIn('c5a', result)

    # ==================== C5a PHASE-A RECORDS ====================

    def test_givenExportWithoutProjectColumn_whenPhaseARecordsAsked_thenRefusedWithReason(self):
        # Given an export without project_id
        export = Export().retries('d-ok', 1, 11, due={1: 10.9})

        # When decision C5a's phase-a records are asked for
        result = self.analyse(export, HOT, utc(600), utc(0), str(self.path / 'backend.log'), '20',
                              columns=COLUMNS[:-1], expect_exit=2)

        # Then the script says why instead of guessing the project
        self.assertIn('project_id', result.stderr)

    def test_givenStartsInPhaseA_whenAnalysed_thenStartsPerSecondOfEndpointAndProject(self):
        # Given 21 starts of a1 within one second, one start of another endpoint of A's project,
        # one of B's project, and starts outside phase a
        export = Export()
        for index in range(21):
            export.attempt(f'd-burst-{index}', 1, 30.0 + index * 0.045, outcome='SUCCEEDED')
        export.attempt('d-other', 1, 30.5, endpoint=OTHER, outcome='SUCCEEDED')
        export.attempt('d-b', 1, 30.6, endpoint=HEALTHY, project=PROJECT_B, outcome='SUCCEEDED')
        export.attempt('d-before', 1, -5, outcome='SUCCEEDED').attempt('d-after', 1, 601, outcome='SUCCEEDED')

        # When the phase-a records are computed with a start limit of 20
        c5a = self.phase_a(export)['c5a']

        # Then the endpoint's and the project's starts are counted in [T0, phase b) only
        self.assertEqual(21, c5a['endpoint_starts'])
        self.assertEqual(22, c5a['project_starts'])
        self.assertEqual(1, c5a['other_endpoint_starts_of_project'])
        self.assertEqual(21, c5a['endpoint_max_starts_in_one_utc_second'])
        self.assertEqual(22, c5a['project_max_starts_in_one_utc_second'])
        self.assertEqual(22, c5a['project_max_starts_in_any_one_second_window'])
        self.assertEqual(1, c5a['project_utc_seconds_at_or_above_limit'])

    def test_givenDueTimesInBackendLog_whenAnalysed_thenLatenessOfEveryJudgedGap(self):
        # Given two gaps within D-04: one started 0.1 s after its due time, one 0.5 s after
        export = Export().retries('d-1', 1, 11.0, due={1: 10.9}).retries('d-2', 2, 12.5, due={1: 12.0})

        # When the phase-a records are computed
        c5a = self.phase_a(export)['c5a']

        # Then the lateness is the start minus the logged due time
        self.assertEqual(2, c5a['d04_gaps_with_due_time'])
        self.assertEqual(0, c5a['d04_gaps_without_due_time'])
        self.assertAlmostEqual(0.1, c5a['lateness_seconds_p50'], places=3)
        self.assertAlmostEqual(0.5, c5a['lateness_seconds_max'], places=3)
        self.assertEqual(0, c5a['lateness_over_1s'])

    def test_givenGapsOutsideDFour_whenAnalysed_thenEachIsAttributedByThePreRegisteredRule(self):
        # Given gaps outside step 1 (band 5 to 15 s) of every kind:
        # schedule: the logged due time itself lies outside the band;
        # early: started 6 s before its due time;
        # start_rate: due within the band and late while A's project started at its limit (20 per
        # second, then 18.5 per second, and a top-second draw only 0.998 s late);
        # other: late with no project start, or behind a lane of 17 per second;
        # due_unknown: no log line for the attempt before it
        export = (Export()
                  .retries('d-schedule', 100.0, 115.6, due={1: 115.5})
                  .retries('d-early', 150.0, 154.0, due={1: 160.0})
                  .retries('d-rate', 200.0, 217.0, due={1: 214.0})
                  .retries('d-other', 300.0, 318.0, due={1: 314.0})
                  .retries('d-slow-lane', 450.0, 467.0, due={1: 464.0})
                  .retries('d-near-limit', 500.0, 517.0, due={1: 515.0})
                  .retries('d-top-second', 550.0, 565.003, due={1: 564.005}))
        export.attempt('d-unknown', 1, 400.0, logged=False).attempt('d-unknown', 2, 420.0)
        export.fill(214.0, 60, 3.0).fill(464.0, 51, 3.0).fill(515.0, 37, 2.0).fill(564.005, 20, 0.998)

        # When the phase-a records are computed with a start limit of 20
        result = self.phase_a(export)
        c5a = result['c5a']

        # Then the D-04 count is unchanged, every outside gap has exactly one class, only
        # start_rate is excused, and a counted gap fails the part
        self.assertEqual(8, result['d04_gaps_outside_count'])
        self.assertEqual({'schedule': 1, 'early': 1, 'start_rate': 3, 'other': 2, 'due_unknown': 1},
                         c5a['outside_attribution'])
        classes = {gap['delivery']: gap['class'] for gap in c5a['outside']}
        self.assertEqual({'d-schedule': 'schedule', 'd-early': 'early', 'd-rate': 'start_rate',
                          'd-near-limit': 'start_rate', 'd-top-second': 'start_rate', 'd-other': 'other',
                          'd-slow-lane': 'other', 'd-unknown': 'due_unknown'}, classes)
        rate = next(gap for gap in c5a['outside'] if gap['delivery'] == 'd-rate')
        self.assertEqual(20, rate['project_starts_last_second'])
        self.assertAlmostEqual(3.0, rate['lateness_seconds'], places=3)
        self.assertEqual(4, c5a['lateness_over_1s'])
        self.assertEqual(1, c5a['early_starts'])
        self.assertAlmostEqual(-6.0, c5a['lateness_seconds_min'], places=3)
        self.assertEqual(5, c5a['counted_outside'])
        self.assertEqual(3, c5a['excused_start_rate'])
        self.assertEqual('FAIL', c5a['verdict_from_export'])

    def test_givenEarlyStartInsideTheBand_whenAnalysed_thenCountedAsEarly(self):
        # Given a retry that started 2 s before its due time but inside step 1's band
        export = Export().retries('d-early-inside', 10.0, 20.0, due={1: 22.0})

        # When the phase-a records are computed
        c5a = self.phase_a(export)['c5a']

        # Then it is counted although the gap is within D-04
        self.assertEqual(1, c5a['early_starts'])
        self.assertEqual({'schedule': 0, 'early': 1, 'start_rate': 0, 'other': 0, 'due_unknown': 0}, c5a['outside_attribution'])
        self.assertEqual(1, c5a['counted_outside'])
        self.assertEqual('FAIL', c5a['verdict_from_export'])

    def test_givenDueTimesWithAndWithoutFraction_whenAnalysed_thenBothParse(self):
        # Given nextAttemptAt as Instant.toString writes it: whole seconds and milliseconds
        export = Export().retries('d-whole', 1.0, 11.0).retries('d-millis', 2.0, 12.5)
        export.log.append(json.dumps({'message': 'Delivery attempt finished', 'deliveryId': 'd-whole', 'cycle': '0',
                                      'attempt': '1', 'nextAttemptAt': '2026-12-20T10:00:10Z'}))
        export.log.append(json.dumps({'message': 'Delivery attempt finished', 'deliveryId': 'd-millis', 'cycle': '0',
                                      'attempt': '1', 'nextAttemptAt': '2026-12-20T10:00:12.400Z'}))

        # When the phase-a records are computed
        c5a = self.phase_a(export)['c5a']

        # Then both due times are found: lateness 1.0 s and 0.1 s
        self.assertEqual(0, c5a['d04_gaps_without_due_time'])
        self.assertAlmostEqual(1.0, c5a['lateness_seconds_max'], places=3)
        self.assertAlmostEqual(0.1, c5a['lateness_seconds_min'], places=3)

    # ==================== C5a VERDICT ====================

    def test_givenFullPhaseWithinTheRules_whenAnalysed_thenPassIfTheInputChecksHold(self):
        # Given a phase with every step above its floor, all gaps within D-04 and the log complete
        export = full_phase(Export())

        # When the phase-a records are computed
        result = self.phase_a(export)

        # Then only the checks outside the export (V1, V3) remain
        self.assertEqual([], result['c5a']['steps_below_floor'])
        self.assertEqual('PASS if V1 and V3 hold', result['c5a']['verdict_from_export'])

    def test_givenMoreExcludedGapsThanTheCeiling_whenAnalysed_thenNotMet(self):
        # Given a full phase plus 100 slow first attempts (each gap after one is excluded)
        export = full_phase(Export())
        for index in range(100):
            export.retries(f'd-slow-{index}', 20.0 + index, 32.0 + index, due={1: 31.5 + index})
            export.rows[-2]['completed_at'] = utc(22.0 + index)

        # When the phase-a records are computed
        c5a = self.phase_a(export)['c5a']

        # Then the excluded and excused gaps exceed 1 % of the judged ones: not met
        self.assertEqual(100, c5a['excluded_slow_attempt'])
        self.assertGreater(c5a['excused_and_excluded'], c5a['excused_ceiling'])
        self.assertEqual('NOT MET', c5a['verdict_from_export'])

    def test_givenTooFewJudgedGaps_whenAnalysed_thenNotMet(self):
        # Given a thin phase: two cycles only
        export = Export().retries('d-1', 1, 11, due={1: 10.9}).retries('d-2', 2, 12.5, due={1: 12.0})

        # When the phase-a records are computed
        c5a = self.phase_a(export)['c5a']

        # Then every step is below its floor
        self.assertEqual(['1', '2', '3'], c5a['steps_below_floor'])
        self.assertEqual('NOT MET', c5a['verdict_from_export'])

    def test_givenLeaseExpiryOrMissingAttemptNumber_whenAnalysed_thenFail(self):
        cases = {
            'lease expired': lambda export: export.rows[-1].update(error_code='LEASE_EXPIRED'),
            'attempt number missing': lambda export: export.retries('d-gap', 30.0).attempt('d-gap', 3, 110.0),
        }
        for name, change in cases.items():
            with self.subTest(name):
                # Given a full phase with one lease expiry, or a cycle missing an attempt number
                export = full_phase(Export())
                change(export)

                # When the phase-a records are computed
                c5a = self.phase_a(export)['c5a']

                # Then phase a's part fails
                self.assertEqual('FAIL', c5a['verdict_from_export'])

    def test_givenLogStartingAfterThePhase_whenAnalysed_thenNotMet(self):
        # Given a full phase whose backend log begins 10 s after T0 (rotated before the capture)
        export = full_phase(Export())
        export.log.insert(0, json.dumps({'@timestamp': utc(10), 'message': 'Delivery claim'}))

        # When the phase-a records are computed
        c5a = self.phase_a(export)['c5a']

        # Then the attribution would not be exact: not met
        self.assertEqual(utc(10), c5a['log_first_timestamp'])
        self.assertEqual('NOT MET', c5a['verdict_from_export'])

    def test_givenNoAttemptOfTheEndpoint_whenPhaseARecordsAsked_thenRefused(self):
        # Given an export without any attempt of a1
        export = Export().attempt('d-b', 1, 5.0, endpoint=HEALTHY, project=PROJECT_B, outcome='SUCCEEDED')

        # When the phase-a records are asked for
        result = self.analyse(export, HOT, utc(600), utc(0), str(self.path / 'backend.log'), '20', expect_exit=2)

        # Then the script refuses instead of reporting an empty phase
        self.assertIn('0 projects', result.stderr)

    # ==================== EXPORT ====================

    def test_givenExportWindow_whenAttemptsExported_thenProjectIdIsTheLastColumn(self):
        # Given the documented export function
        match = EXPORT.search(GAME_DAY.read_text(encoding='utf-8'))
        self.assertIsNotNone(match, 'no export_window() in the game-day procedure')

        # When its attempts query is read
        attempts = [line for line in match.group(0).splitlines() if 'FROM delivery_attempts a' in line]

        # Then it selects the attempt's project last, after the columns game day 2 had
        self.assertEqual(1, len(attempts))
        self.assertIn('a.http_status, a.project_id FROM delivery_attempts a', attempts[0])


if __name__ == '__main__':
    unittest.main()
