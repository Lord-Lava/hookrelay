import assert from 'node:assert/strict';
import { describe, test } from 'node:test';

import { formatInstant, formatPaise, tryAgainIn } from '#lib/format.ts';

// ==================== MONEY TESTS ====================

describe('formatPaise', () => {
  test('givenPaise149900_whenFormatted_thenRupeeString', () => {
    // Given
    const paise = 149_900;

    // When
    const formatted = formatPaise(paise);

    // Then
    assert.equal(formatted, '₹1,499.00');
  });

  const amounts: ReadonlyArray<readonly [name: string, paise: bigint | number, expected: string]> = [
    ['givenZeroPaise_whenFormatted_thenZeroRupees', 0, '₹0.00'],
    ['givenSubRupeeAmount_whenFormatted_thenPaddedPaise', 5, '₹0.05'],
    ['givenNegativeSubRupeeAmount_whenFormatted_thenMinusSign', -5, '-₹0.05'],
    ['givenNegativeAmount_whenFormatted_thenMinusSignAndExactRemainder', -149_901, '-₹1,499.01'],
    ['givenLakhAmount_whenFormatted_thenIndianGrouping', 10_000_000, '₹1,00,000.00'],
    ['givenBigIntBeyondSafeInteger_whenFormatted_thenExactDigits', 9_007_199_254_740_993n, '₹9,00,71,99,25,47,409.93'],
  ];
  for (const [name, paise, expected] of amounts) {
    test(name, () => {
      // Given / When
      const formatted = formatPaise(paise);

      // Then
      assert.equal(formatted, expected);
    });
  }

  const invalid: ReadonlyArray<readonly [name: string, paise: number]> = [
    ['givenFractionalPaise_whenFormatted_thenRangeError', 1.5],
    ['givenUnsafeInteger_whenFormatted_thenRangeError', 2 ** 53],
    ['givenNotANumber_whenFormatted_thenRangeError', Number.NaN],
  ];
  for (const [name, paise] of invalid) {
    test(name, () => {
      // Given / When / Then
      assert.throws(() => formatPaise(paise), RangeError);
    });
  }
});

// ==================== INSTANT TESTS ====================

describe('formatInstant', () => {
  test('givenUtcInstant_whenFormatted_thenIsoWithZone', () => {
    // Given
    const instant = '2026-12-07T04:30:00Z';

    // When
    const formatted = formatInstant(instant);

    // Then
    assert.equal(formatted, '2026-12-07T04:30:00Z');
  });

  const instants: ReadonlyArray<readonly [name: string, instant: string, expected: string]> = [
    ['givenOffsetInstant_whenFormatted_thenUtcWithZone', '2026-12-07T10:00:00+05:30', '2026-12-07T04:30:00Z'],
    ['givenMillisecondInstant_whenFormatted_thenMillisecondsKept', '2026-12-07T04:30:00.123Z', '2026-12-07T04:30:00.123Z'],
    ['givenMicrosecondInstant_whenFormatted_thenTruncatedToMilliseconds', '2026-12-07T04:30:00.123456Z', '2026-12-07T04:30:00.123Z'],
  ];
  for (const [name, instant, expected] of instants) {
    test(name, () => {
      // Given / When
      const formatted = formatInstant(instant);

      // Then
      assert.equal(formatted, expected);
    });
  }

  const ambiguous: ReadonlyArray<readonly [name: string, instant: string]> = [
    ['givenInstantWithoutZone_whenFormatted_thenRangeError', '2026-12-07T04:30:00'],
    ['givenDateOnly_whenFormatted_thenRangeError', '2026-12-07'],
    ['givenImpossibleTime_whenFormatted_thenRangeError', '2026-12-07T25:00:00Z'],
    ['givenFreeText_whenFormatted_thenRangeError', 'yesterday'],
  ];
  for (const [name, instant] of ambiguous) {
    test(name, () => {
      // Given / When / Then
      assert.throws(() => formatInstant(instant), RangeError);
    });
  }
});

// ==================== WAIT TESTS ====================

describe('tryAgainIn', () => {
  const waits: ReadonlyArray<readonly [name: string, seconds: number, expected: string]> = [
    ['givenOneSecond_whenWaitWritten_thenSingular', 1, 'Try again in 1 second.'],
    ['givenThirtySeconds_whenWaitWritten_thenPlural', 30, 'Try again in 30 seconds.'],
    ['givenZeroSeconds_whenWaitWritten_thenPlural', 0, 'Try again in 0 seconds.'],
    ['givenThousandsOfSeconds_whenWaitWritten_thenGrouped', 3600, 'Try again in 3,600 seconds.'],
  ];
  for (const [name, seconds, expected] of waits) {
    test(name, () => {
      // Given / When / Then
      assert.equal(tryAgainIn(seconds), expected);
    });
  }
});
