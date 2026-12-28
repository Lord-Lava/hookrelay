// The country check of a new sign-up (ADR-042, amendment of step MW.8): only the first submission is
// checked, before the Worker reads the body or counts anything, so a refusal stores nothing and says
// nothing about an address. Every way to confirm or withdraw works from everywhere.
import assert from 'node:assert/strict';
import { describe, test } from 'node:test';
import { ISO_3166_1, listedCountryRules, parseCountryRules } from '../../src/config/waitlist-countries.ts';
import { ROUTES } from '../src/app.ts';
import type { ChallengeVerifier } from '../src/challenge.ts';
import { HOUR, loadConfig } from '../src/config.ts';
import { countryDecision, TEST_COUNTRY_HEADER } from '../src/country.ts';
import { bodyOf, Harness } from './harness.ts';

const { countries } = parseCountryRules(listedCountryRules);
const LISTED = countries[0]!;
const OFF_LIST = [...ISO_3166_1].find((code) => !countries.includes(code))!;
/** What Cloudflare reports when it knows no country: nothing, null, its code for unknown, and the Tor network. */
const UNKNOWN: readonly (string | null)[] = [null, '', 'XX', 'T1'];

/** Every row of every table, to compare the whole database before and after. */
function everything(h: Harness): string {
  const tables = h.db.sqlite.prepare("SELECT name FROM sqlite_master WHERE type = 'table' AND name NOT LIKE 'sqlite_%' ORDER BY name").all() as { name: string }[];
  assert.ok(tables.length >= 10);
  return JSON.stringify(tables.map(({ name }) => [name, h.db.rows(name).map((row) => Object.values(row).map((value) => (value instanceof Uint8Array ? [...value] : value)))]));
}

async function text(response: Response): Promise<string> {
  const headers = [...response.headers.entries()].map(([name, value]) => `${name}: ${value}`).sort().join('\n');
  return `${response.status}\n${headers}\n${(await response.text()).replace(/"requestId":"[^"]*"/, '')}`;
}

// ==================== THE DECISION ====================

describe('the decision', () => {
  const rules = { countries: ['IN', 'LK'], unknownCountry: 'refuse' } as const;
  const cases: [unknown, string][] = [
    ['IN', 'open'], ['LK', 'open'], ['DE', 'not-open'], ['AU', 'not-open'], ['XK', 'not-open'],
    ['XX', 'unknown'], ['T1', 'unknown'], [null, 'unknown'], [undefined, 'unknown'], ['', 'unknown'], ['in', 'unknown'], ['IND', 'unknown'], [91, 'unknown'],
  ];
  for (const [reported, expected] of cases) {
    test(`givenReportedCountry_${String(reported)}_whenDecided_then_${expected}`, () => {
      assert.equal(countryDecision(rules, reported), expected);
    });
  }

  test('givenUnknownCountriesAccepted_whenDecided_thenOpenButAKnownCountryOffTheListStaysRefused', () => {
    const accepting = { ...rules, unknownCountry: 'accept' } as const;
    for (const reported of UNKNOWN) assert.equal(countryDecision(accepting, reported), 'open');
    assert.equal(countryDecision(accepting, 'DE'), 'not-open');
  });
});

// ==================== THE FIRST SUBMISSION ====================

describe('a new sign-up', () => {
  for (const country of countries) {
    test(`givenListedCountry_whenSubmitting_thenAccepted (${country})`, async () => {
      const h = new Harness();
      assert.equal((await h.submit('listed@mail.example', { country })).status, 202);
      assert.equal(h.db.count('waitlist_entry'), 1);
    });
  }

  for (const [country, code] of [[OFF_LIST, 'country-not-open'], ...UNKNOWN.map((value) => [value, 'country-unknown'] as const)] as const) {
    test(`givenCountryNotOpen_whenSubmitting_thenForbiddenAndNothingWrittenAnywhere (${String(country)})`, async () => {
      let challenges = 0;
      const verifier: ChallengeVerifier = { verify: async () => { challenges += 1; return 'ok'; } };
      const h = new Harness({ verifier });
      let statements = 0;
      const prepare = h.db.prepare.bind(h.db);
      h.db.prepare = (query: string) => { statements += 1; return prepare(query); };
      const before = everything(h);
      const response = await h.submit('refused@mail.example', { country, extra: { designPartnerContact: true } });
      assert.equal(response.status, 403);
      assert.equal(response.headers.get('Content-Type'), 'application/problem+json');
      const { requestId: _id, ...problem } = await bodyOf(response);
      assert.deepEqual(problem, { type: 'about:blank', title: 'Forbidden', status: 403, code });
      assert.equal(everything(h), before, 'no address, hash, counter, idempotency record, mail or funnel count');
      assert.equal(statements, 0, 'the database is not even asked');
      assert.equal(challenges, 0, 'the challenge token and the client address go to nobody');
      assert.equal((h.env.RL_SUBMIT as unknown as { calls: number }).calls, 0, 'not even a keyed hash of the client address leaves the request');
      assert.equal(h.pending.length, 0);
    });
  }

  test('givenRefusedSignUp_whenLogged_thenTheCodeButNeverTheCountry', async () => {
    const h = new Harness();
    await h.submit('refused@mail.example', { country: OFF_LIST });
    assert.equal(h.logs.length, 1);
    const { requestId: _id, durationMs: _ms, ...line } = JSON.parse(h.logs[0]!) as Record<string, unknown>;
    assert.deepEqual(line, { route: 'waitlist.submit', outcome: 'refused', code: 'country-not-open' });
  });

  test('givenAcceptedSignUp_whenStoredAndLogged_thenTheCountryIsNowhere', async () => {
    const h = new Harness();
    const country = countries.at(-1)!;
    await h.submit('accepted@mail.example', { country });
    const columns = (h.db.sqlite.prepare("SELECT m.name AS t, p.name AS c FROM sqlite_master m JOIN pragma_table_info(m.name) p WHERE m.type = 'table'").all() as { t: string; c: string }[]);
    assert.equal(columns.some(({ c }) => /country|geo/.test(c)), false);
    assert.ok(!everything(h).includes(`"${country}"`) && !new RegExp(`\\b${country}\\b`).test(h.logs.join('\n')));
  });

  test('givenAddressInAnyState_whenRefusedForItsCountry_thenTheAnswerIsTheSame', async () => {
    const h = new Harness();
    const answers: string[] = [await text(await h.submit('state@mail.example', { country: OFF_LIST }))];
    await h.submit('state@mail.example');
    answers.push(await text(await h.submit('state@mail.example', { country: OFF_LIST })));
    await h.confirmLatest();
    answers.push(await text(await h.submit('state@mail.example', { country: OFF_LIST })));
    await h.post('/api/v1/waitlist/unsubscribe', { manageToken: await h.link('manage') });
    answers.push(await text(await h.submit('state@mail.example', { country: OFF_LIST })));
    // Nor does the answer depend on whether the body is valid at all: it is never read.
    answers.push(await text(await h.submit('not-an-address', { country: OFF_LIST })));
    answers.push(await text(await h.post('/api/v1/waitlist', '{"broken":', {}, OFF_LIST)));
    assert.equal(new Set(answers).size, 1);
  });

  test('givenIdempotencyKeyOfAnAcceptedSignUp_whenRepeatedFromAnotherCountry_thenRefusedAsAnyOther', async () => {
    const h = new Harness();
    const key = crypto.randomUUID();
    assert.equal((await h.submit('replay@mail.example', { key })).status, 202);
    assert.equal((await h.submit('replay@mail.example', { key, country: OFF_LIST })).status, 403);
  });

  test('givenForeignOriginOrMaintenance_whenSubmittedFromAnywhere_thenThoseAnswersComeFirst', async () => {
    const h = new Harness();
    const foreign = await h.post('/api/v1/waitlist', h.submission('a@mail.example'), { Origin: 'https://other.example' }, OFF_LIST);
    assert.equal((await bodyOf(foreign)).code, 'origin-rejected');
    const closed = new Harness({ env: { MAINTENANCE_MODE: 'on' } });
    assert.equal((await closed.submit('a@mail.example', { country: OFF_LIST })).status, 503);
  });
});

// ==================== EVERYTHING ELSE WORKS FROM EVERYWHERE ====================

describe('confirming and withdrawing', () => {
  test('givenRouteTable_whenRead_thenOnlyTheFirstSubmissionChecksTheCountry', () => {
    assert.deepEqual(ROUTES.filter((route) => route.listedCountriesOnly === true).map((route) => route.name), ['waitlist.submit']);
  });

  for (const country of [OFF_LIST, 'T1', null]) {
    test(`givenAnyCountry_whenConfirmingAnsweringUnsubscribingAndErasing_thenEachWorks (${String(country)})`, async () => {
      const h = new Harness();
      await h.submit('traveller@mail.example');
      const mail = (await h.captured())[0]!;
      const confirmed = await h.post('/api/v1/waitlist/confirmations', { token: mail.confirmToken }, {}, country);
      assert.equal(confirmed.status, 200);
      const { followUpToken } = await bodyOf(confirmed);
      assert.equal((await h.post('/api/v1/waitlist/follow-up', { followUpToken, formVersion: 'f1', useCase: 'exploring' }, {}, country)).status, 204);
      assert.equal((await h.post('/api/v1/waitlist/unsubscribe', { manageToken: mail.manageToken }, {}, country)).status, 200);
      h.clock.advance(HOUR);
      const oneClick = h.request(`/api/v1/waitlist/unsubscribe/${mail.oneClickToken}`, { body: 'List-Unsubscribe=One-Click', headers: { 'Content-Type': 'application/x-www-form-urlencoded' }, country });
      assert.equal((await h.fetch(oneClick)).status, 200);
      assert.equal((await h.post('/api/v1/waitlist/erasure', { manageToken: mail.manageToken }, {}, country)).status, 200);
      assert.equal(h.db.count('waitlist_entry'), 0);
      assert.equal((await h.fetch(h.request('/api/v1/health', { method: 'GET', country }))).status, 200);
    });
  }
});

// ==================== THE TEST COUNTRY (PREVIEW AND LOCAL ONLY) ====================

describe('the test country header', () => {
  test('givenHeaderWithoutTheSetting_whenSubmitting_thenIgnored', async () => {
    const h = new Harness();
    const send = (header: string, country: string) => h.post('/api/v1/waitlist', h.submission('header@mail.example'), { 'Idempotency-Key': crypto.randomUUID(), [TEST_COUNTRY_HEADER]: header }, country);
    assert.equal((await send(LISTED, OFF_LIST)).status, 403, 'it cannot open the door');
    assert.equal((await send(OFF_LIST, LISTED)).status, 202, 'nor close it');
  });

  test('givenTheSetting_whenHeaderSent_thenItReplacesTheReportedCountryAndWithoutItCloudflaresCounts', async () => {
    const h = new Harness({ env: { COUNTRY_TEST_HEADER: 'on' } });
    const code = async (header: string | null, country: string | null) => {
      const response = await h.post('/api/v1/waitlist', h.submission('header@mail.example'), { 'Idempotency-Key': crypto.randomUUID(), ...(header === null ? {} : { [TEST_COUNTRY_HEADER]: header }) }, country);
      return response.status === 202 ? 'accepted' : (await bodyOf(response)).code;
    };
    assert.equal(await code(LISTED, OFF_LIST), 'accepted');
    assert.equal(await code(OFF_LIST, LISTED), 'country-not-open');
    assert.equal(await code('XX', LISTED), 'country-unknown');
    assert.equal(await code(null, LISTED), 'accepted');
    assert.equal(await code(null, OFF_LIST), 'country-not-open');
    assert.equal(await code(null, null), 'country-unknown');
    assert.equal((await loadConfig(h.env)).testCountryHeader, true);
  });
});
