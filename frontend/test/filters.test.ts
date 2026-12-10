import assert from 'node:assert/strict';
import { describe, test } from 'node:test';

import { activeFilterCount, checkDeliveriesQuery, isInstant, localDateTimeToUtcIso, parseDeliveryFilters, sentInstant, utcIsoToLocalDateTime } from '#lib/delivery-filters.ts';

// The deliveries filters of docs/FRONTEND_PLAN.md F.6 D and H.1 (design E.16): the status enum, an
// endpoint UUID and a created range whose datetime-local values the browser converts to UTC ISO.

const ENDPOINT_ID = '7c4d2e10-8a3b-4f5c-9e61-0b2d4a6c8e1f';

// ==================== VALIDATION TESTS ====================

describe('delivery filters', () => {
  test('givenInvalidStatusFilter_whenValidated_thenRejected', () => {
    // Given / When
    const checked = parseDeliveryFilters({ status: 'dead_lettered' });

    // Then: the enum is case-sensitive, as the backend's
    assert.deepEqual(checked, { ok: false, errors: { status: 'Choose one of the listed statuses.' } });
  });

  test('givenEveryStatusAndValidValues_whenValidated_thenAccepted', () => {
    // Given
    const statuses = ['PENDING', 'IN_PROGRESS', 'RETRY_SCHEDULED', 'DELIVERED', 'DEAD_LETTERED', 'CANCELLED'];

    // When
    const checked = statuses.map((status) =>
      parseDeliveryFilters({ status, endpointId: ENDPOINT_ID.toUpperCase(), createdAfter: '2026-12-01T00:00:00Z', createdBefore: '2026-12-02T00:00:00.000Z' }),
    );

    // Then
    for (const [index, result] of checked.entries()) {
      assert.deepEqual(result, {
        ok: true,
        value: { status: statuses[index], endpointId: ENDPOINT_ID, createdAfter: '2026-12-01T00:00:00Z', createdBefore: '2026-12-02T00:00:00.000Z' },
      });
    }
  });

  test('givenEmptyValues_whenValidated_thenNoFilter', () => {
    // Given / When: an untouched GET form sends empty fields
    const checked = parseDeliveryFilters({ status: '', endpointId: '', createdAfter: '', createdBefore: '' });

    // Then
    assert.deepEqual(checked, { ok: true, value: {} });
    assert.equal(activeFilterCount(checked.ok ? checked.value : {}), 0);
  });

  const invalid: ReadonlyArray<readonly [name: string, query: Record<string, string | string[]>, field: string]> = [
    ['givenEndpointIdNotUuid_whenValidated_thenRejected', { endpointId: '../endpoints' }, 'endpointId'],
    ['givenLocalTimeWithoutZone_whenValidated_thenRejected', { createdAfter: '2026-12-01T10:00' }, 'createdAfter'],
    ['givenImpossibleDate_whenValidated_thenRejected', { createdAfter: '2026-02-30T10:00:00Z' }, 'createdAfter'],
    ['givenRepeatedStatus_whenValidated_thenRejected', { status: ['PENDING', 'DELIVERED'] }, 'status'],
    ['givenEndBeforeStart_whenValidated_thenRejected', { createdAfter: '2026-12-02T00:00:00Z', createdBefore: '2026-12-01T00:00:00Z' }, 'createdBefore'],
    ['givenEqualStartAndEnd_whenValidated_thenRejected', { createdAfter: '2026-12-02T00:00:00Z', createdBefore: '2026-12-02T05:30:00+05:30' }, 'createdBefore'],
  ];
  for (const [name, query, field] of invalid) {
    test(name, () => {
      // Given / When
      const checked = parseDeliveryFilters(query);

      // Then
      assert.equal(checked.ok, false);
      assert.deepEqual(Object.keys(checked.ok ? {} : checked.errors), [field]);
    });
  }

  test('givenInstantsWithOffsetsAndFractions_whenChecked_thenOnlyRealInstantsPass', () => {
    // Given / When / Then
    assert.deepEqual(
      ['2026-12-08T10:15:30.123456789Z', '2026-12-08T15:45+05:30', '2024-02-29T00:00:00Z', '2026-12-08T24:00:00Z', '2026-12-08 10:15:00Z', '0000-01-01T00:00:00Z'].map(isInstant),
      [true, true, true, false, false, false],
    );
  });
});

// ==================== TIME ZONE CONVERSION TESTS ====================

describe('datetime-local conversion', () => {
  test('givenLocalDateTime_whenConverted_thenUtcIso', () => {
    // Given: a browser in India (UTC+05:30, no daylight saving)
    const local = '2026-12-08T15:45';

    // When
    const utc = localDateTimeToUtcIso(local, 'Asia/Kolkata');

    // Then
    assert.equal(utc, '2026-12-08T10:15:00.000Z');
  });

  test('givenLocalDateTimeInDaylightSavingZone_whenConverted_thenOffsetOfThatDate', () => {
    // Given / When / Then: New York is UTC-4 in July and UTC-5 in December
    assert.equal(localDateTimeToUtcIso('2026-07-01T09:30:15', 'America/New_York'), '2026-07-01T13:30:15.000Z');
    assert.equal(localDateTimeToUtcIso('2026-12-01T09:30', 'America/New_York'), '2026-12-01T14:30:00.000Z');
  });

  test('givenWallTimeSkippedByDaylightSaving_whenConverted_thenAnInstantNearIt', () => {
    // Given: 02:30 does not exist in New York on 8 March 2026
    const utc = localDateTimeToUtcIso('2026-03-08T02:30', 'America/New_York');

    // When / Then: one of the instants around the gap, never null
    assert.ok(utc === '2026-03-08T07:30:00.000Z' || utc === '2026-03-08T06:30:00.000Z', utc ?? 'null');
  });

  test('givenMalformedLocalValue_whenConverted_thenNull', () => {
    // Given / When / Then
    assert.deepEqual(['2026-12-08', '2026-13-01T10:00', '2026-12-08T10:00Z', ''].map((value) => localDateTimeToUtcIso(value, 'UTC')), [null, null, null, null]);
  });

  test('givenUtcInstant_whenShownInLocalInput_thenRoundTrips', () => {
    // Given
    const utc = '2026-12-08T10:15:00.000Z';

    // When
    const local = utcIsoToLocalDateTime(utc, 'Asia/Kolkata');

    // Then
    assert.equal(local, '2026-12-08T15:45');
    assert.equal(localDateTimeToUtcIso(local ?? '', 'Asia/Kolkata'), utc);
    assert.equal(utcIsoToLocalDateTime('2026-12-08T10:15:07Z', 'UTC'), '2026-12-08T10:15:07');
  });
});

// ==================== HIDDEN FIELD TESTS ====================

describe('created-range hidden field', () => {
  const cases: ReadonlyArray<readonly [name: string, local: string | null, current: string, expected: string]> = [
    ['givenUntouchedControlWithInstantInUrl_whenSent_thenCurrentInstantSent', null, '2026-12-01T04:30:00Z', '2026-12-01T04:30:00Z'],
    ['givenUntouchedControlWithInvalidValueInUrl_whenSent_thenNothingSent', null, 'yesterday', ''],
    ['givenClearedControl_whenSent_thenNothingSent', '', '2026-12-01T04:30:00Z', ''],
    ['givenChangedControl_whenSent_thenConvertedUtcInstantSent', '2026-12-01T10:00:00', 'yesterday', '2026-12-01T04:30:00.000Z'],
  ];
  for (const [name, local, current, expected] of cases) {
    test(name, () => {
      // Given / When / Then: the browser's zone is Asia/Kolkata (UTC+5:30)
      assert.equal(sentInstant(local, current, 'Asia/Kolkata'), expected);
    });
  }
});

// ==================== LIST QUERY TESTS ====================

describe('deliveries list query', () => {
  const brokenLinks: ReadonlyArray<readonly [name: string, query: Record<string, string>]> = [
    ['givenLimitOver100_whenListQueryChecked_thenPageLinkInvalidAndNoFieldError', { limit: '500' }],
    ['givenMalformedCursor_whenListQueryChecked_thenPageLinkInvalidAndNoFieldError', { cursor: '%%%' }],
    ['givenCursorOf129Characters_whenListQueryChecked_thenPageLinkInvalidAndNoFieldError', { cursor: 'a'.repeat(129) }],
  ];
  for (const [name, query] of brokenLinks) {
    test(name, () => {
      // Given / When
      const checked = checkDeliveriesQuery({ status: 'DEAD_LETTERED', ...query }, 20);

      // Then: no field error (the summary would point at no field), the first page of the valid filters
      assert.deepEqual([checked.pageLinkInvalid, checked.fieldErrors, checked.limit, checked.filters.ok], [true, {}, 20, true]);
    });
  }

  test('givenInvalidStatusAndCursor_whenListQueryChecked_thenFieldErrorAndPageLinkInvalid', () => {
    // Given / When
    const checked = checkDeliveriesQuery({ status: 'GONE', cursor: '%%%', limit: '50' }, 20);

    // Then: the status stays a field error; the links use the default page size
    assert.deepEqual([checked.pageLinkInvalid, Object.keys(checked.fieldErrors), checked.limit], [true, ['status'], 20]);
  });

  test('givenValidQuery_whenListQueryChecked_thenNoProblem', () => {
    // Given / When
    const checked = checkDeliveriesQuery({ limit: '50', cursor: 'abc_DEF-123' }, 20);

    // Then
    assert.deepEqual([checked.pageLinkInvalid, checked.fieldErrors, checked.limit], [false, {}, 50]);
  });
});
