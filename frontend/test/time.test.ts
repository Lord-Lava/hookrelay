import assert from 'node:assert/strict';
import { describe, test } from 'node:test';

import { formatLocalExact, formatRelative, formatTooltip, formatUtcExact, formatUtcExactLines, parseInstant } from '#lib/time.ts';

// docs/design/dashboard.md section F.4 (D-UI5, Q-D3): fixed en-GB patterns, 24-hour clock, the
// browser's time zone; the expected strings are Node.js's ICU output. The end-to-end test
// givenMembersPageInKolkata_whenJoinedTimeHovered_thenIcuTooltipStaysOnTheTooltipAndEscapeHidesIt
// (e2e/organizations.spec.ts) checks that Chromium's and Firefox's tooltip text equals
// formatTooltip's for the same instant and zone.

const INSTANT = '2026-12-08T10:15:30Z';
const KOLKATA = 'Asia/Kolkata';
const SECOND = 1000;
const MINUTE = 60 * SECOND;
const HOUR = 60 * MINUTE;
const DAY = 24 * HOUR;

// ==================== EXACT TIME TESTS ====================

describe('exact times', () => {
  test('givenUtcInstant_whenFormattedForServer_thenExactUtcText', () => {
    // Given / When
    const text = formatUtcExact(INSTANT);

    // Then
    assert.equal(text, '8 Dec 2026, 10:15:30 UTC');
  });

  test('givenInstantWithOffset_whenFormattedForServer_thenSameUtcText', () => {
    // Given / When
    const text = formatUtcExact('2026-12-08T15:45:30+05:30');

    // Then
    assert.equal(text, '8 Dec 2026, 10:15:30 UTC');
  });

  test('givenUtcInstant_whenFormattedAsListLines_thenDateLineAndTimeLineOfTheServerText', () => {
    // Given / When
    const lines = formatUtcExactLines('2026-09-28T23:59:59Z');

    // Then: the widest date line of a month (RelativeTime.module.css sizes a list's time for it)
    assert.deepEqual(lines, ['28 Sept 2026,', '23:59:59 UTC']);
    assert.equal(lines.join(' '), formatUtcExact('2026-09-28T23:59:59Z'));
  });

  test('givenKolkataTimeZone_whenFormattedForDetailPage_thenLocalTimeWithOffset', () => {
    // Given / When
    const text = formatLocalExact(INSTANT, KOLKATA);

    // Then
    assert.equal(text, '8 Dec 2026, 15:45:30 GMT+5:30');
  });

  test('givenKolkataTimeZone_whenTooltipFormatted_thenLocalThenUtc', () => {
    // Given / When
    const text = formatTooltip(INSTANT, KOLKATA);

    // Then
    assert.equal(text, '8 Dec 2026, 15:45:30 GMT+5:30 · 8 Dec 2026, 10:15:30 UTC');
  });

  const invalid: ReadonlyArray<readonly [name: string, value: string]> = [
    ['givenInstantWithoutZone_whenParsed_thenRangeError', '2026-12-08T10:15:30'],
    ['givenDateOnly_whenParsed_thenRangeError', '2026-12-08'],
    ['givenFreeText_whenParsed_thenRangeError', 'yesterday'],
  ];
  for (const [name, value] of invalid) {
    test(name, () => {
      // Given / When / Then
      assert.throws(() => parseInstant(value), RangeError);
    });
  }
});

// ==================== RELATIVE TIME TESTS ====================

describe('relative times', () => {
  const now = Date.parse(INSTANT);
  const ago = (milliseconds: number): string => new Date(now - milliseconds).toISOString();

  test('givenInstantFiftyNineSecondsAgo_whenFormattedRelative_thenJustNow', () => {
    // Given / When
    const text = formatRelative(ago(59 * SECOND), now, { timeZone: KOLKATA });

    // Then
    assert.equal(text, 'just now');
  });

  test('givenInstantTwoDaysAgo_whenFormattedRelative_thenTwoDaysAgo', () => {
    // Given / When
    const text = formatRelative(ago(2 * DAY + HOUR), now, { timeZone: KOLKATA });

    // Then
    assert.equal(text, '2 days ago');
  });

  test('givenInstantEightDaysAgoSameYear_whenFormattedRelative_thenDayAndMonth', () => {
    // Given / When
    const text = formatRelative(ago(8 * DAY), now, { timeZone: KOLKATA });

    // Then
    assert.equal(text, '30 Nov');
  });

  const cases: ReadonlyArray<readonly [name: string, offset: number, past: boolean, expected: string]> = [
    ['givenPastEventThirtySecondsAhead_whenFormattedRelative_thenJustNowDespiteSkew', 30 * SECOND, true, 'just now'],
    ['givenDeadlineThirtySecondsAhead_whenFormattedRelative_thenInUnderAMinute', 30 * SECOND, false, 'in under a minute'],
    ['givenInstantThreeMinutesAgo_whenFormattedRelative_thenFlooredMinutes', -(3 * MINUTE + 50 * SECOND), true, '3 min ago'],
    ['givenDeadlineInThreeMinutes_whenFormattedRelative_thenInThreeMin', 3 * MINUTE + 5 * SECOND, false, 'in 3 min'],
    ['givenInstantFiveHoursAgo_whenFormattedRelative_thenHours', -(5 * HOUR + 59 * MINUTE), true, '5 hr ago'],
    ['givenInstantOneDayAgo_whenFormattedRelative_thenOneDayAgo', -(DAY + MINUTE), true, '1 day ago'],
    ['givenDeadlineInSevenDays_whenFormattedRelative_thenDayAndMonth', 7 * DAY, false, '15 Dec'],
    ['givenInstantOneYearAgo_whenFormattedRelative_thenDayMonthAndYear', -365 * DAY, true, '8 Dec 2025'],
  ];
  for (const [name, offset, past, expected] of cases) {
    test(name, () => {
      // Given
      const instant = new Date(now + offset).toISOString();

      // When
      const text = formatRelative(instant, now, { timeZone: KOLKATA, past });

      // Then
      assert.equal(text, expected);
    });
  }
});
