// The end dates of the waitlist (src/config/waitlist-end.json): what follows from them, which file is
// broken, and that no person anywhere signs up or stays stored after the promised day of their own calendar.
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import path from 'node:path';
import { describe, test } from 'node:test';
import { countryPageProblems } from '../scripts/check-countries.ts';
import { closing } from '../src/content/waitlist.ts';
import { listedCountryRules, parseCountryRules } from '../src/config/waitlist-countries.ts';
import { listedWaitlistEnd, parseWaitlistEnd, utcTime } from '../src/config/waitlist-end.ts';
import { DAY, HOUR } from '../worker/src/config.ts';
import { DAILY_CRON } from '../worker/src/scheduled.ts';

const dates = (signUpsEnd: unknown, deletedBy: unknown, more: Record<string, unknown> = {}) => ({ signUpsEnd, deletedBy, ...more });
const end = parseWaitlistEnd(listedWaitlistEnd)!;
const iso = (at: number) => new Date(at).toISOString();

describe('the committed dates', () => {
  test('givenCommittedDates_whenParsed_thenTheDecidedDaysInTheZoneWhereADayEndsFirst', () => {
    assert.deepEqual([end.lastSignUpDay, end.lastStorageDay], ['5 April 2027', '26 April 2027']);
    assert.deepEqual([end.signUpsEnd, end.confirmationsEnd, end.deletionStarts, end.storageEnds, end.deletedBy].map(iso), [
      '2027-04-05T10:00:00.000Z', '2027-04-07T10:00:00.000Z', '2027-04-24T10:00:00.000Z', '2027-04-25T10:00:00.000Z', '2027-04-26T10:00:00.000Z',
    ]);
  });

  test('givenAnyTimeZone_whenTheLastMomentIsReadOnItsCalendar_thenNeverAfterThePromisedDay', () => {
    const local = (at: number, timeZone: string) => new Intl.DateTimeFormat('en-GB', { day: 'numeric', month: 'long', year: 'numeric', timeZone }).format(at);
    const day = (text: string) => Date.parse(`${text} UTC`);
    for (const timeZone of [...Intl.supportedValuesOf('timeZone'), 'UTC', 'Etc/GMT-14', 'Etc/GMT+12']) {
      assert.ok(day(local(end.signUpsEnd - 1, timeZone)) <= day(end.lastSignUpDay), `sign-up: ${timeZone}`);
      assert.ok(day(local(end.deletedBy - 1, timeZone)) <= day(end.lastStorageDay), `storage: ${timeZone}`);
    }
  });

  test('givenTheDailyCleanup_whenTheDeletionBegins_thenTwoRunsBeforeThePromisedMomentOneOfThemWithTheStorageStillOpen', () => {
    const [minute, hour] = DAILY_CRON.split(' ').map(Number) as [number, number];
    const runs: number[] = [];
    for (let at = end.deletionStarts - (end.deletionStarts % DAY) + hour * HOUR + minute * 60_000; at < end.deletedBy; at += DAY) if (at >= end.deletionStarts) runs.push(at);
    assert.deepEqual(runs.map(iso), ['2027-04-25T03:17:00.000Z', '2027-04-26T03:17:00.000Z']);
    assert.ok(runs[0]! < end.storageEnds && runs[1]! > end.storageEnds);
  });

  test('givenThePage_whenRead_thenItNamesBothDaysAndTheHour', () => {
    assert.equal(closing!.dates.text, `This form closes on ${end.lastSignUpDay} at ${utcTime(end.signUpsEnd)}. We delete every entry by ${end.lastStorageDay}; the history of our database ends 7 days later.`);
    const { countries } = parseCountryRules(listedCountryRules);
    const page = (text: string) => ({ 'a.html': `<waitlist-form><p data-countries="x">x</p><p data-end-dates>${text}</p></waitlist-form>` });
    const missing = (text: string) => countryPageProblems(page(text), countries, end).some((problem) => /when it closes/.test(problem));
    assert.equal(missing(closing!.dates.text), false);
    assert.equal(missing(`This form closes on ${end.lastSignUpDay}.`), true);
  });
});

describe('the shutdown runbook', () => {
  test('givenTheRunbook_whenRead_thenItNamesTheDatesOfTheConfiguration', () => {
    const runbook = readFileSync(path.resolve(import.meta.dirname, '..', '..', 'docs', 'runbooks', 'marketing-waitlist-shutdown.md'), 'utf8');
    const named = (at: number) => `${new Intl.DateTimeFormat('en-GB', { day: 'numeric', month: 'long', year: 'numeric', timeZone: 'UTC' }).format(at)}, ${utcTime(at).slice(0, 5)}`;
    assert.match(runbook, /\*\*Before April: a rehearsal on the preview\. NOT DONE\.\*\*/);
    for (const at of [end.signUpsEnd, end.confirmationsEnd, end.storageEnds, end.deletedBy, end.signUpsEnd + 30 * DAY]) assert.ok(runbook.includes(named(at)), named(at));
  });
});

describe('another file', () => {
  test('givenOtherDates_whenParsed_thenEverythingFollows', () => {
    const other = parseWaitlistEnd(dates('2028-03-01T00:00:00+05:30', '2028-03-06T00:00:00Z'))!;
    assert.deepEqual([other.lastSignUpDay, other.lastStorageDay, iso(other.signUpsEnd)], ['29 February 2028', '5 March 2028', '2028-02-29T18:30:00.000Z']);
    assert.equal(parseWaitlistEnd(dates(null, null, { $comment: 'x' })), null);
  });

  const good = '2027-04-06T00:00:00+14:00';
  const broken: [string, unknown, RegExp][] = [
    ['no object', 'x', /not an object/],
    ['one date only', dates(good, null), /deletedBy must be a midnight/],
    ['no offset', dates('2027-04-06T00:00:00', good), /signUpsEnd must be a midnight/],
    ['a date without a time', dates('2027-04-06', good), /signUpsEnd must be a midnight/],
    ['another time of day', dates('2027-04-06T10:00:00Z', good), /signUpsEnd must be a midnight/],
    ['a day that does not exist', dates('2027-04-31T00:00:00Z', '2027-05-27T00:00:00Z'), /signUpsEnd must be a midnight/],
    ['an offset that does not exist', dates('2027-04-06T00:00:00+15:00', good), /signUpsEnd must be a midnight/],
    ['the deletion before the end', dates('2027-06-27T00:00:00Z', '2027-06-06T00:00:00Z'), /at least five days/],
    ['too few days between', dates('2027-06-06T00:00:00Z', '2027-06-10T00:00:00Z'), /at least five days/],
    // Deleting too early cannot be undone, so that takes a second change (EARLIEST_DELETION).
    ['last year', dates('2026-04-06T00:00:00+14:00', '2026-04-27T00:00:00+14:00'), /before 26 April 2027/],
    ['a wrong month', dates('2027-01-06T00:00:00+14:00', '2027-01-27T00:00:00+14:00'), /before 26 April 2027/],
    ['a day too early', dates(good, '2027-04-26T00:00:00+14:00'), /before 26 April 2027/],
    ['an unknown field', dates(good, '2027-04-27T00:00:00+14:00', { zone: 'x' }), /unknown field zone/],
  ];
  for (const [name, value, expected] of broken) {
    test(`givenBrokenDates_whenParsed_thenRefused (${name})`, () => {
      assert.throws(() => parseWaitlistEnd(value), expected);
    });
  }
});
