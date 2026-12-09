import assert from 'node:assert/strict';
import { describe, test } from 'node:test';

import { isBeyondLastPage, keysetHref, keysetSearch, lastPage, offsetSearch, PAGE_SIZES, pageCount, parseKeysetPage, parseOffsetPage } from '#lib/paging.ts';

// docs/FRONTEND_PLAN.md F.6 H.1: keyset and offset paging values are validated before any of them
// reaches a backend query string, and every request carries an explicit limit, or page and size.

// ==================== OFFSET VALIDATION TESTS ====================

describe('offset paging', () => {
  test('givenNegativePage_whenValidated_thenRejected', () => {
    // Given / When
    const checked = parseOffsetPage({ page: '-1' }, { defaultSize: PAGE_SIZES.endpoints });

    // Then
    assert.deepEqual(checked, { ok: false, errors: { page: 'Use a page number of 0 or more.' } });
  });

  test('givenSizeOver100_whenValidated_thenRejected', () => {
    // Given / When
    const checked = parseOffsetPage({ size: '101' }, { defaultSize: PAGE_SIZES.endpoints });

    // Then
    assert.deepEqual(checked, { ok: false, errors: { size: 'Use a page size from 1 to 100.' } });
  });

  const malformed: ReadonlyArray<readonly [name: string, query: Record<string, string | string[]>]> = [
    ['givenFractionalPage_whenValidated_thenRejected', { page: '1.5' }],
    ['givenExponentPage_whenValidated_thenRejected', { page: '1e3' }],
    ['givenLeadingZeroPage_whenValidated_thenRejected', { page: '01' }],
    ['givenRepeatedPage_whenValidated_thenRejected', { page: ['0', '1'] }],
    ['givenZeroSize_whenValidated_thenRejected', { size: '0' }],
    ['givenTextSize_whenValidated_thenRejected', { size: '20; DROP' }],
  ];
  for (const [name, query] of malformed) {
    test(name, () => {
      // Given / When / Then
      assert.equal(parseOffsetPage(query, { defaultSize: 20 }).ok, false);
    });
  }

  test('givenNoPageOrSize_whenValidated_thenFirstPageOfDefaultSize', () => {
    // Given / When / Then
    assert.deepEqual(parseOffsetPage({}, { defaultSize: PAGE_SIZES.subscriptions }), { ok: true, value: { page: 0, size: 50 } });
  });

  test('givenNoPageOrSize_whenOffsetRequestBuilt_thenExplicitPageAndSizeSent', () => {
    // Given / When
    const search = offsetSearch({}, PAGE_SIZES.endpoints);

    // Then
    assert.equal(search.toString(), 'page=0&size=20');
  });

  test('givenTotals_whenPagesCounted_thenAtLeastOnePageAndLastPageNumber', () => {
    // Given / When / Then
    assert.deepEqual([pageCount(0, 20), pageCount(20, 20), pageCount(25, 20), lastPage(25, 20), lastPage(0, 20)], [1, 1, 2, 1, 0]);
    assert.deepEqual([isBeyondLastPage(1, 20, 25), isBeyondLastPage(2, 20, 25), isBeyondLastPage(1, 20, 0)], [false, true, true]);
  });
});

// ==================== KEYSET VALIDATION TESTS ====================

describe('keyset paging', () => {
  test('givenCursorOver128Characters_whenValidated_thenRejected', () => {
    // Given
    const cursor = 'a'.repeat(129);

    // When
    const checked = parseKeysetPage({ cursor }, { defaultLimit: PAGE_SIZES.deliveries });

    // Then
    assert.deepEqual(checked, { ok: false, errors: { cursor: 'This page link is no longer valid.' } });
  });

  test('givenCursorOf128Characters_whenValidated_thenAccepted', () => {
    // Given
    const cursor = 'A_-9'.repeat(32);

    // When / Then
    assert.deepEqual(parseKeysetPage({ cursor }, { defaultLimit: 20 }), { ok: true, value: { limit: 20, cursor } });
  });

  const invalid: ReadonlyArray<readonly [name: string, query: Record<string, string>]> = [
    ['givenCursorWithPercentEncoding_whenValidated_thenRejected', { cursor: 'abc%2F' }],
    ['givenCursorWithAmpersand_whenValidated_thenRejected', { cursor: 'abc&status=DELIVERED' }],
    ['givenEmptyCursor_whenValidated_thenRejected', { cursor: '' }],
    ['givenLimitOver100_whenValidated_thenRejected', { limit: '101' }],
    ['givenZeroLimit_whenValidated_thenRejected', { limit: '0' }],
  ];
  for (const [name, query] of invalid) {
    test(name, () => {
      // Given / When / Then
      assert.equal(parseKeysetPage(query, { defaultLimit: 20 }).ok, false);
    });
  }

  test('givenNamedParameters_whenValidated_thenOnlyThoseRead', () => {
    // Given: the delivery page names its two lists' parameters apart
    const query = { attemptsLimit: '10', attemptsCursor: 'b3Bh', cursor: 'not read' };

    // When
    const checked = parseKeysetPage(query, { defaultLimit: PAGE_SIZES.attempts, limitParam: 'attemptsLimit', cursorParam: 'attemptsCursor' });

    // Then
    assert.deepEqual(checked, { ok: true, value: { limit: 10, cursor: 'b3Bh' } });
  });

  test('givenNoLimit_whenKeysetRequestBuilt_thenExplicitDefaultSent', () => {
    // Given / When
    const deliveries = keysetSearch({}, PAGE_SIZES.deliveries, { status: 'DEAD_LETTERED' });
    const attempts = keysetSearch({ cursor: 'Y3Vyc29y' }, PAGE_SIZES.attempts);

    // Then
    assert.equal(deliveries.toString(), 'limit=20&status=DEAD_LETTERED');
    assert.equal(attempts.toString(), 'limit=50&cursor=Y3Vyc29y');
  });

  test('givenInvalidValues_whenRequestBuilt_thenThrowsBeforeAnyRequest', () => {
    // Given / When / Then
    assert.throws(() => keysetSearch({ limit: 101 }, 20), TypeError);
    assert.throws(() => keysetSearch({ cursor: '../x' }, 20), TypeError);
    assert.throws(() => offsetSearch({ page: -1 }, 20), TypeError);
    assert.throws(() => offsetSearch({ size: 0 }, 20), TypeError);
  });
});

// ==================== KEYSET LINK TESTS ====================

describe('keyset links', () => {
  test('givenCyclesListWithFragment_whenNextPageLinked_thenLimitOtherListCursorAndFragment', () => {
    // Given: the cycles list of a delivery whose attempts list is on its second page
    const link = { path: '/projects/p/deliveries/d', limit: 50, filters: { attemptsLimit: '50', attemptsCursor: 'a1' }, limitParam: 'cyclesLimit', cursorParam: 'cyclesCursor', fragment: '#cycles' };

    // When / Then: "Next page" and "First page" return to the cycles section
    assert.equal(keysetHref(link, 'c2'), '/projects/p/deliveries/d?cyclesLimit=50&attemptsLimit=50&attemptsCursor=a1&cyclesCursor=c2#cycles');
    assert.equal(keysetHref(link), '/projects/p/deliveries/d?cyclesLimit=50&attemptsLimit=50&attemptsCursor=a1#cycles');
  });

  test('givenListWithoutFragment_whenLinked_thenNoFragment', () => {
    // Given / When / Then
    assert.equal(keysetHref({ path: '/x', limit: 20, filters: {}, limitParam: 'limit', cursorParam: 'cursor', fragment: '' }, 'n'), '/x?limit=20&cursor=n');
  });
});
