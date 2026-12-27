// The list of the countries whose people may sign up (src/config/waitlist-countries.json): the committed
// list, what makes a list invalid, and the names that the page shows.
import assert from 'node:assert/strict';
import { describe, test } from 'node:test';
import { countryNames, ISO_3166_1, listedCountryRules, parseCountryRules } from '../src/config/waitlist-countries.ts';

const rules = (change: Record<string, unknown> = {}) => ({ countries: ['IN', 'AU'], unknownCountry: 'refuse', ...change });

describe('the committed list', () => {
  test('givenCommittedList_whenParsed_thenTheMaintainersFirstListAndUnknownRefused', () => {
    assert.deepEqual(parseCountryRules(listedCountryRules), { countries: ['AU', 'BT', 'HK', 'IN', 'US'], unknownCountry: 'refuse' });
  });

  test('givenIsoCodes_whenCounted_thenAllAssignedCodesAndEachHasAName', () => {
    assert.equal(ISO_3166_1.size, 249);
    const names = countryNames([...ISO_3166_1]);
    assert.equal(new Set(names).size, 249);
    assert.ok(names.every((name) => name.length > 3), 'no code or abbreviation stands for a name');
    // Cloudflare's own special codes and codes that ISO does not assign.
    for (const code of ['XX', 'T1', 'EU', 'UK', 'XK', 'ZZ']) assert.equal(ISO_3166_1.has(code), false, code);
  });
});

describe('a changed list', () => {
  test('givenAnotherValidList_whenParsed_thenAccepted', () => {
    assert.deepEqual(parseCountryRules(rules({ countries: ['LK'], unknownCountry: 'accept', $comment: 'x' })), { countries: ['LK'], unknownCountry: 'accept' });
  });

  const broken: [string, unknown, RegExp][] = [
    ['no object', ['IN'], /not an object/],
    ['nothing', undefined, /not an object/],
    ['an empty list', rules({ countries: [] }), /at least one code/],
    ['no list', rules({ countries: 'IN' }), /at least one code/],
    ['a lower-case code', rules({ countries: ['in'] }), /"in" is not an ISO/],
    ['a code that is no country', rules({ countries: ['IN', 'UK'] }), /"UK" is not an ISO/],
    ['the code for an unknown country', rules({ countries: ['XX'] }), /"XX" is not an ISO/],
    ['a number', rules({ countries: [91] }), /91 is not an ISO/],
    ['a country twice', rules({ countries: ['IN', 'AU', 'IN'] }), /listed twice/],
    ['no rule for an unknown country', rules({ unknownCountry: undefined }), /refuse or accept/],
    ['another rule for an unknown country', rules({ unknownCountry: 'ask' }), /refuse or accept/],
    ['an unknown field', rules({ country: 'IN' }), /unknown field country/],
  ];
  for (const [name, value, expected] of broken) {
    test(`givenBrokenList_whenParsed_thenRefused (${name})`, () => {
      assert.throws(() => parseCountryRules(value), expected);
    });
  }

  test('givenCodes_whenNamed_thenPlainEnglishNamesInAlphabeticalOrder', () => {
    assert.deepEqual(countryNames(['US', 'IN', 'HK', 'BT', 'AU', 'GB']), ['Australia', 'Bhutan', 'Hong Kong', 'India', 'United Kingdom', 'United States']);
  });
});
