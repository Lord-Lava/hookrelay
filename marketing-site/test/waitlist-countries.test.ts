// The list of the countries whose people may sign up (src/config/waitlist-countries.json): the committed
// list, what makes a list invalid, and the names that the page shows.
import assert from 'node:assert/strict';
import { describe, test } from 'node:test';
import { countryPageProblems } from '../scripts/check-countries.ts';
import { countryNames, ISO_3166_1, listedCountryRules, parseCountryRules } from '../src/config/waitlist-countries.ts';

const rules = (change: Record<string, unknown> = {}) => ({ countries: ['IN', 'AU'], unknownCountry: 'refuse', ...change });

describe('the committed list', () => {
  test('givenCommittedList_whenParsed_thenValidAndUnknownCountriesRefused', () => {
    assert.equal(parseCountryRules(listedCountryRules).unknownCountry, 'refuse');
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

describe('the built form', () => {
  const page = (codes: string, text: string) => ({ 'early-access/index.html': `<waitlist-form><p data-countries="${codes}">${text}</p></waitlist-form>` });
  const sentence = 'This form is for people who are 18 or older and in one of these countries or regions: Hong Kong and India.';

  test('givenFormWithExactlyTheList_whenChecked_thenNoProblem', () => {
    assert.deepEqual(countryPageProblems({ ...page('IN HK', sentence), 'faq/index.html': '<p>Germany</p>' }, ['IN', 'HK']), []);
  });

  const wrong: [string, Record<string, string>, RegExp][] = [
    ['no sentence', { 'a.html': '<waitlist-form></waitlist-form>' }, /does not say who it is for/],
    ['no form at all', { 'a.html': '<p>x</p>' }, /no built page has the waitlist form/],
    ['a missing country', page('IN HK', sentence.replace('Hong Kong and ', '')), /does not name Hong Kong/],
    ['a country that is not listed', page('IN HK', sentence.replace('India', 'India, Nepal')), /names Nepal, which is not on the list/],
    ['other codes than the list', page('IN', sentence), /carries the countries "IN"/],
    ['no age', page('IN HK', sentence.replace('18 or older and ', '')), /18 or older/],
  ];
  for (const [name, pages, expected] of wrong) {
    test(`givenFormThatDiffersFromTheList_whenChecked_thenFails (${name})`, () => {
      const problems = countryPageProblems(pages, ['IN', 'HK']);
      assert.equal(problems.length, 1, JSON.stringify(problems));
      assert.match(problems[0]!, expected);
    });
  }
});
