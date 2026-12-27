// The mail provider's adapter (src/resend.ts) and what the outbox does with its outcomes (ADR-042,
// amendment of 2026-12-27): one request per call with the outbox's idempotency key, the classes of an
// answer, Retry-After, the hold of the whole outbox, the send budget's count, and no provider text,
// address, token or key in a log line. The provider is a fake fetch; nothing leaves the process.
import assert from 'node:assert/strict';
import { describe, test } from 'node:test';
import { DAY, HOUR, loadConfig, MINUTE } from '../src/config.ts';
import { randomBytes, toBase64Url } from '../src/crypto.ts';
import type { OutgoingMail, SendResult } from '../src/mail.ts';
import { queueBetaUpdate, revokeLinks, updateCapacity } from '../src/ops.ts';
import { dispatchDue, PASS_LIMIT } from '../src/outbox.ts';
import { classify, HOLD_DEFAULTS, MAX_ANSWER_BYTES, resendTransport, retryAfterMs } from '../src/resend.ts';
import { Harness, T0 } from './harness.ts';

const BASE = 'http://127.0.0.1:9';
const KEY = `re_test_${'k'.repeat(24)}`;
const ID = '49a3999c-0ce1-4ea6-ab68-afcd6dc2e794';
const MAIL: OutgoingMail = {
  outboxId: 'o', kind: 'confirm', to: 'person@mail.example', from: 'Name <waitlist@updates.site.example>', replyTo: 'privacy@site.example', subject: 'S', text: 'T', html: '<p>T</p>',
  headers: { 'List-Unsubscribe': '<https://site.example/u>', 'List-Unsubscribe-Post': 'List-Unsubscribe=One-Click' }, idempotencyKey: 'o.1',
};

interface Call { url: string; init: RequestInit; headers: Headers; body: Record<string, unknown> }
type Answer = Response | 'hang' | 'refused';
const error = (status: number, name: string, message = 'text', headers: Record<string, string> = {}) =>
  new Response(JSON.stringify({ statusCode: status, name, message }), { status, headers });

/** A provider that answers from a script (default: accepted) and records every request. */
function provider(...answers: Answer[]): { fetcher: typeof fetch; calls: Call[] } {
  const calls: Call[] = [];
  const fetcher = (async (url: string | URL | Request, init: RequestInit = {}) => {
    calls.push({ url: String(url), init, headers: new Headers(init.headers), body: JSON.parse(String(init.body)) as Record<string, unknown> });
    const answer = answers.shift() ?? new Response(JSON.stringify({ id: ID }));
    if (answer === 'refused') throw new TypeError('fetch failed');
    if (answer === 'hang') return new Promise<Response>((_resolve, reject) => init.signal!.addEventListener('abort', () => reject(new DOMException('aborted', 'AbortError'))));
    return answer;
  }) as typeof fetch;
  return { fetcher, calls };
}

const send = (answer: Answer) => resendTransport({ apiKey: KEY, baseUrl: BASE }, provider(answer).fetcher, () => T0).send(MAIL, new AbortController().signal);

/** A local Worker with the resend transport and the scripted provider; mail waits for the cron. */
function resendHarness(fetcher: typeof fetch, env: Record<string, unknown> = {}): Harness {
  return new Harness({ hold: true, fetcher, env: {
    MAIL_TRANSPORT: 'resend', RESEND_API_KEY: KEY, RESEND_BASE_URL: BASE, PROVIDER_EVENTS_KEY: `whsec_${Buffer.from(randomBytes(24)).toString('base64')}`,
    BUDGET_IP_SUBMIT_HOUR: '50', ...env,
  } });
}

const sends = (h: Harness, scope = 'global_send_day') => Number(h.db.sqlite.prepare('SELECT coalesce(sum(count), 0) AS n FROM rate_counter WHERE scope = ?').get(scope)!.n);
const rows = (h: Harness) => h.db.rows('email_outbox');

// ==================== THE REQUEST ====================

describe('the request', () => {
  test('givenMail_whenSent_thenOnePostWithKeyIdempotencyKeyAndUnsubscribeHeaders', async () => {
    const { fetcher, calls } = provider();
    const result = await resendTransport({ apiKey: KEY, baseUrl: BASE }, fetcher).send(MAIL, new AbortController().signal);
    assert.deepEqual(result, { ok: true, messageId: ID });
    assert.equal(calls.length, 1);
    const { url, init, headers, body } = calls[0]!;
    assert.equal(url, `${BASE}/emails`);
    assert.equal(init.method, 'POST');
    assert.equal(init.redirect, 'manual', "never followed; workerd refuses 'error'");
    assert.equal(headers.get('Authorization'), `Bearer ${KEY}`);
    assert.equal(headers.get('Idempotency-Key'), 'o.1');
    assert.ok(headers.get('User-Agent'), 'the provider refuses a request without one');
    assert.deepEqual(body, { from: MAIL.from, to: [MAIL.to], reply_to: MAIL.replyTo, subject: 'S', text: 'T', html: '<p>T</p>', headers: MAIL.headers });
  });

  test('givenNoReplyAddress_whenSent_thenFieldLeftOut', async () => {
    const { fetcher, calls } = provider();
    await resendTransport({ apiKey: KEY, baseUrl: BASE }, fetcher).send({ ...MAIL, replyTo: null }, new AbortController().signal);
    assert.equal('reply_to' in calls[0]!.body, false);
  });
});

// ==================== THE CLASSES OF AN ANSWER ====================

describe('the classes of an answer', () => {
  const unknown = { ok: false, code: 'provider_unavailable' };
  const permanent = { ok: false, code: 'rejected_permanent' };
  const credentials = { ok: false, code: 'rate_limited', reason: 'credentials', retryAfterMs: HOLD_DEFAULTS.credentials };
  const cases: [string, () => Answer, SendResult][] = [
    ['accepted without a readable id', () => new Response('not json', { status: 200 }), { ok: true, messageId: null }],
    ['accepted with an unexpected id', () => new Response(JSON.stringify({ id: '<script>' }), { status: 200 }), { ok: true, messageId: null }],
    ['400 with a bad field', () => error(400, 'validation_error', 'Invalid `to` field: person@mail.example'), permanent as SendResult],
    ['422', () => error(422, 'missing_required_field'), permanent as SendResult],
    ['409 with another body: this key\'s first mail was taken', () => error(409, 'invalid_idempotent_request'), { ok: true, messageId: null }],
    ['409 while the first request runs', () => error(409, 'concurrent_idempotent_requests'), unknown as SendResult],
    ['400 for a malformed key', () => error(400, 'validation_error', 'API key is invalid'), credentials as SendResult],
    ['401', () => error(401, 'restricted_api_key'), credentials as SendResult],
    ['403 for an unverified domain', () => error(403, 'validation_error', 'The domain is not verified'), credentials as SendResult],
    ['429 without Retry-After', () => error(429, 'rate_limit_exceeded'), { ok: false, code: 'rate_limited', reason: 'rate', retryAfterMs: HOLD_DEFAULTS.rate }],
    ['429 with Retry-After', () => error(429, 'rate_limit_exceeded', '', { 'Retry-After': '7' }), { ok: false, code: 'rate_limited', reason: 'rate', retryAfterMs: 7000 }],
    // T0 is 10:00 UTC: the daily quota ends 14 hours later, whatever a shorter Retry-After says.
    ['429 for the daily quota', () => error(429, 'daily_quota_exceeded', '', { 'Retry-After': '1' }), { ok: false, code: 'rate_limited', reason: 'quota', retryAfterMs: 14 * HOUR }],
    ['429 for the monthly quota', () => error(429, 'monthly_quota_exceeded'), { ok: false, code: 'rate_limited', reason: 'quota', retryAfterMs: HOLD_DEFAULTS.monthlyQuota }],
    ['500', () => error(500, 'application_error'), unknown as SendResult],
    ['503 with Retry-After', () => error(503, 'service_unavailable', '', { 'Retry-After': '600' }), { ok: false, code: 'provider_unavailable', retryAfterMs: 600_000 }],
    ['a redirect', () => new Response(null, { status: 307, headers: { Location: 'https://other.example/' } }), unknown as SendResult],
    ['404', () => error(404, 'not_found'), unknown as SendResult],
    ['no connection', () => 'refused', unknown as SendResult],
  ];
  for (const [name, answer, expected] of cases) {
    test(`givenProviderAnswer_whenClassified_thenItsClass (${name})`, async () => {
      assert.deepEqual(await send(answer()), expected);
    });
  }

  test('givenAbortedRequest_whenClassified_thenTimeout', async () => {
    const controller = new AbortController();
    const pending = resendTransport({ apiKey: KEY, baseUrl: BASE }, provider('hang').fetcher).send(MAIL, controller.signal);
    controller.abort();
    assert.deepEqual(await pending, { ok: false, code: 'timeout' });
  });

  test('givenOversizedAnswer_whenRead_thenReadingStopsAtTheLimit', async () => {
    let pulled = 0;
    let cancelled = false;
    const body = new ReadableStream<Uint8Array>({
      pull(controller) {
        pulled += 1;
        controller.enqueue(new Uint8Array(4096).fill(32));
      },
      cancel() {
        cancelled = true;
      },
    });
    assert.deepEqual(await send(new Response(body, { status: 200 })), { ok: true, messageId: null });
    assert.equal(cancelled, true);
    assert.ok(pulled <= MAX_ANSWER_BYTES / 4096 + 3, `${pulled} chunks read`);
  });

  const headers: [string | null, number | undefined][] = [
    [null, undefined], ['5', 5000], [' 0 ', 0], ['-1', undefined], ['1.5', undefined], ['soon', undefined], ['999999999', 7 * DAY],
    ['Wed, 16 Dec 2026 10:02:00 GMT', 2 * MINUTE], ['Wed, 16 Dec 2026 09:00:00 GMT', 0], ['2026-12-16', undefined],
  ];
  for (const [value, expected] of headers) {
    test(`givenRetryAfterHeader_whenRead_thenMillisecondsFromNow (${String(value)})`, () => {
      assert.equal(retryAfterMs(value, T0), expected);
    });
  }

  test('givenUnknownErrorName_whenClassified_thenTheStatusDecides', () => {
    assert.deepEqual(classify(429, {}, undefined, T0), { ok: false, code: 'rate_limited', reason: 'rate', retryAfterMs: HOLD_DEFAULTS.rate });
    assert.deepEqual(classify(200, {}, undefined, T0), { ok: true, messageId: null });
  });
});

// ==================== THE OUTBOX WITH THE PROVIDER ====================

describe('the outbox with the provider', () => {
  test('givenNewSubmission_whenDispatched_thenSentWithTheProvidersIdAndSenderIdentity', async () => {
    const { fetcher, calls } = provider();
    const h = resendHarness(fetcher);
    await h.submit('sent@mail.example');
    await h.cron();
    assert.equal(calls.length, 1);
    assert.equal(rows(h)[0]!.status, 'sent');
    assert.equal(rows(h)[0]!.provider_message_id, ID);
    const { senderIdentity } = await loadConfig(h.env);
    for (const part of ['text', 'html']) {
      assert.ok(String(calls[0]!.body[part]).includes(senderIdentity.name), `${part} names the sender`);
      assert.ok(String(calls[0]!.body[part]).includes(senderIdentity.postalAddress), `${part} has the postal address`);
    }
  });

  test('givenLostAnswer_whenRetried_thenSameKeySameBodyAndOneCountInTheBudget', async () => {
    const { fetcher, calls } = provider('refused', error(500, 'application_error'));
    const h = resendHarness(fetcher);
    await h.submit('lost@mail.example');
    for (let round = 0; round < 3; round += 1) {
      await h.cron();
      h.clock.advance(HOUR);
    }
    assert.equal(calls.length, 3);
    assert.equal(new Set(calls.map((call) => call.headers.get('Idempotency-Key'))).size, 1);
    assert.equal(new Set(calls.map((call) => String(call.init.body))).size, 1, 'the provider refuses the same key with another body');
    assert.equal(rows(h)[0]!.status, 'sent');
    assert.equal(sends(h), 1);
    assert.equal(sends(h, 'global_send_hour'), 1);
  });

  test('givenProviderOutageOverAllAttempts_whenItEnds_thenTheBudgetIsNotUsedUp', async () => {
    const { fetcher, calls } = provider(...Array.from({ length: 12 }, () => error(503, 'service_unavailable')));
    const h = resendHarness(fetcher, { BUDGET_SEND_24_HOURS: '2' });
    await h.submit('outage@mail.example');
    for (let round = 0; round < 12; round += 1) {
      await h.cron();
      h.clock.advance(100 * MINUTE);
    }
    await h.submit('after@mail.example');
    await h.cron();
    await h.cron();
    assert.equal(calls.length, 14);
    assert.deepEqual(rows(h).map((row) => row.status), ['sent', 'sent'], 'both within a budget of two');
  });

  test('givenPermanentRefusal_whenDispatched_thenFailedAndItsCountGivenBack', async () => {
    const { fetcher } = provider(error(422, 'missing_required_field'));
    const h = resendHarness(fetcher);
    await h.submit('refused@mail.example');
    await h.cron();
    assert.equal(rows(h)[0]!.status, 'failed');
    assert.equal(rows(h)[0]!.last_error_code, 'rejected_permanent');
    assert.equal(sends(h), 0);
    assert.equal(sends(h, 'global_send_hour'), 0);
  });

  test('givenRateLimited_whenManyMailsWait_thenOneCallUntilRetryAfterHasPassed', async () => {
    const { fetcher, calls } = provider(error(429, 'rate_limit_exceeded', '', { 'Retry-After': '600' }));
    const h = resendHarness(fetcher);
    for (const name of ['a', 'b', 'c']) await h.submit(`${name}@mail.example`);
    await h.cron();
    assert.equal(calls.length, 1, 'the pass ends at the refusal');
    assert.match(h.logs.at(-1)!, /"held_rate":1/);
    assert.equal(sends(h), 0, 'nothing was sent, so nothing is counted');
    // A new submission during the hold waits too.
    h.clock.advance(MINUTE);
    await h.submit('d@mail.example');
    for (let minute = 0; minute < 8; minute += 1) {
      await h.cron();
      h.clock.advance(MINUTE);
    }
    assert.equal(calls.length, 1, 'no call before the time the provider asked for');
    h.clock.advance(2 * MINUTE);
    await h.cron();
    assert.equal(calls.length, 5);
    assert.ok(rows(h).every((row) => row.status === 'sent' && row.attempts === 1), 'a held attempt is not counted');
  });

  test('givenRefusedCredentials_whenCronRuns_thenMailWaitsAndTheLogLineIsAnError', async () => {
    const { fetcher, calls } = provider(error(401, 'validation_error'), error(401, 'validation_error'));
    const h = resendHarness(fetcher);
    await h.submit('key@mail.example');
    await h.cron();
    const line = JSON.parse(h.logs.at(-1)!) as { outcome: string; counts: Record<string, number> };
    assert.equal(line.outcome, 'error');
    assert.equal(line.counts.held_credentials, 1);
    assert.equal(rows(h)[0]!.status, 'pending', 'a mail is not lost to a wrong key');
    h.clock.advance(HOLD_DEFAULTS.credentials + 10_000);
    await h.cron();
    h.clock.advance(HOLD_DEFAULTS.credentials + 10_000);
    await h.cron();
    assert.equal(calls.length, 3);
    assert.equal(rows(h)[0]!.status, 'sent');
  });

  test('givenRefusalLongerThanAMailsLife_whenManyMailsWait_thenOneCallAndTheHoldStays', async () => {
    const { fetcher, calls } = provider(...Array.from({ length: 20 }, () => error(429, 'monthly_quota_exceeded', '', { 'Retry-After': String(72 * 3600) })));
    const h = resendHarness(fetcher);
    for (let index = 0; index < 8; index += 1) await h.submit(`burn${index}@mail.example`);
    for (let hour = 0; hour < 22; hour += 1) {
      await h.cron();
      h.clock.advance(HOUR);
    }
    assert.equal(calls.length, 1);
    assert.ok(rows(h).every((row) => row.status === 'pending'));
    assert.ok(rows(h).every((row) => Number(row.next_attempt_at) <= Number(row.give_up_at)), 'no wait past its own end');
    // In the end each mail is given up, and its parameters go.
    h.clock.advance(20 * HOUR);
    await h.cron();
    assert.ok(rows(h).every((row) => row.status === 'failed' && row.params_ciphertext === null));
    assert.equal(calls.length, 1);
  });

  test('givenDailyQuotaUsedUpJustAfterMidnight_whenItResets_thenTheMailIsSent', async () => {
    const { fetcher, calls } = provider(error(429, 'daily_quota_exceeded'));
    const h = resendHarness(fetcher);
    h.clock.now = Date.UTC(2026, 11, 17, 0, 30);
    for (const name of ['q1', 'q2', 'q3']) await h.submit(`${name}@mail.example`);
    await h.cron();
    h.clock.now = Date.UTC(2026, 11, 18, 0, 1);
    await h.cron();
    await h.cron();
    assert.equal(calls.length, 4);
    assert.equal(h.db.count('email_outbox', "status = 'sent'"), 3, '23.5 hours of waiting lose none of them');
  });

  test('givenMoreSignUpsThanTheDaysBudget_whenTheWindowFrees_thenEveryConfirmationIsSent', async () => {
    const { fetcher, calls } = provider();
    const h = resendHarness(fetcher);
    for (let index = 0; index < 30; index += 1) {
      await h.submit(`burst${index}@mail.example`, { ip: `203.0.${index}.7` });
      h.clock.advance(MINUTE);
    }
    for (let minute = 0; minute < 27 * 60; minute += 5) {
      await h.cron();
      h.clock.advance(5 * MINUTE);
    }
    assert.equal(calls.length, 30);
    assert.ok(rows(h).every((row) => row.status === 'sent'));
    // Each arrives while its link still has at least 12 hours.
    assert.ok(rows(h).every((row) => Number(row.completed_at) - Number(row.created_at) < 36 * HOUR));
  });

  test('givenUnknownOutcome_whenRetried_thenGivenUp23HoursAfterTheFirstCall', async () => {
    const { fetcher } = provider(...Array.from({ length: 30 }, () => error(500, 'application_error')));
    const h = resendHarness(fetcher);
    await h.submit('window@mail.example');
    const end = h.clock.now + 23 * HOUR;
    for (let hour = 0; hour < 25; hour += 1) {
      await h.cron();
      assert.equal(rows(h)[0]!.give_up_at, end, "the provider's 24-hour key window has begun");
      h.clock.advance(HOUR);
    }
    assert.equal(rows(h)[0]!.status, 'failed');
  });

  test('givenRevocationAfterAnUnknownOutcome_whenRetried_thenTheSecondKeyIsCountedToo', async () => {
    const { fetcher, calls } = provider('refused');
    const h = resendHarness(fetcher);
    await h.submit('revoked@mail.example');
    await h.cron();
    await revokeLinks(h.db, await loadConfig(h.env), String(h.entry()!.id), h.clock.now);
    h.clock.advance(HOUR);
    await h.cron();
    assert.equal(new Set(calls.map((call) => call.headers.get('Idempotency-Key'))).size, 2);
    assert.equal(sends(h), 2);
  });

  test('givenUpdatesForMorePeopleThanADaysShare_whenQueued_thenSentOverTheFollowingDays', async () => {
    const { fetcher, calls } = provider();
    const h = resendHarness(fetcher, { BUDGET_SEND_24_HOURS: '4' });
    assert.equal(await updateCapacity(h.db, await loadConfig(h.env), h.clock.now), 3 * 14);
    for (let index = 0; index < 6; index += 1) {
      await h.submit(`reader${index}@mail.example`, { ip: `203.0.${index}.7` });
      await h.confirmLatest();
      h.clock.advance(MINUTE);
    }
    h.db.sqlite.exec("UPDATE waitlist_entry SET status = 'confirmed', confirmed_at = updated_at; DELETE FROM email_outbox");
    assert.equal(await queueBetaUpdate(h.db, 'beta-update-t1-placeholder', h.clock.now), 6);
    assert.equal(await updateCapacity(h.db, await loadConfig(h.env), h.clock.now), 3 * 14 - 6, 'the waiting ones are taken off');
    for (let hour = 0; hour < 60; hour += 1) {
      await h.cron();
      h.clock.advance(HOUR);
    }
    assert.equal(calls.length, 6);
    assert.equal(h.db.count('email_outbox', "status = 'sent'"), 6);
    const month = await loadConfig({ ...h.env, BUDGET_SEND_31_DAYS: '12' });
    assert.equal(await updateCapacity(h.db, month, h.clock.now), 12 * 0.75 - 6, 'the last 31 days are taken off');
  });

  test('givenUnknownOutcome_whenThenHeldAndThenDeferred_thenItsEndStays23HoursAfterTheFirstCall', async () => {
    const { fetcher, calls } = provider(error(500, 'application_error'), error(429, 'rate_limit_exceeded', '', { 'Retry-After': '60' }));
    const h = resendHarness(fetcher, { BUDGET_SEND_24_HOURS: '1' });
    await h.submit('guard@mail.example');
    const end = h.clock.now + 23 * HOUR;
    await h.cron();
    h.clock.advance(HOUR);
    await h.cron();
    assert.equal(rows(h)[0]!.last_error_code, 'rate_limited');
    assert.equal(rows(h)[0]!.give_up_at, end);
    h.clock.advance(HOUR);
    // The first call's count still fills the budget of one, and the 429 took its marker away.
    await h.cron();
    assert.equal(rows(h)[0]!.last_error_code, 'budget_exhausted');
    assert.equal(rows(h)[0]!.give_up_at, end, 'a later end would allow a second mail after the key is forgotten');
    assert.equal(calls.length, 2);
  });

  test('givenFirstCallLate_whenLeased_thenTheEndStaysWithinTheLinksLife', async () => {
    const { fetcher } = provider(error(500, 'application_error'));
    const h = resendHarness(fetcher);
    await h.submit('late@mail.example');
    const queued = h.clock.now;
    h.clock.advance(30 * HOUR);
    await h.cron();
    assert.equal(rows(h)[0]!.last_error_code, 'provider_unavailable');
    assert.equal(rows(h)[0]!.give_up_at, queued + 36 * HOUR);
  });

  test('givenRetryAfterOn503_whenLongerThanTheBackoff_thenTheMailWaitsForIt', async () => {
    const { fetcher } = provider(error(503, 'service_unavailable', '', { 'Retry-After': '1800' }));
    const h = resendHarness(fetcher);
    await h.submit('wait@mail.example');
    await h.cron();
    assert.ok(Number(rows(h)[0]!.next_attempt_at) >= h.clock.now + 1_800_000);
  });

  test('givenHangingProvider_whenTimeoutPasses_thenRequestAbortedAndRetriedLater', async () => {
    const { fetcher, calls } = provider('hang');
    const h = resendHarness(fetcher);
    await h.submit('hang@mail.example');
    const config = await loadConfig(h.env);
    await dispatchDue({ db: h.db, config, transport: resendTransport(config.resend!, fetcher), now: () => h.clock.now, sendTimeoutMs: 5 });
    assert.equal(calls[0]!.init.signal!.aborted, true);
    assert.equal(rows(h)[0]!.last_error_code, 'timeout');
  });

  test('givenMoreDueMailThanAPass_whenCronRuns_thenThePassIsBounded', async () => {
    const { fetcher, calls } = provider();
    const h = resendHarness(fetcher, { BUDGET_PREFIX_MAIL_DAY: '100' });
    for (let index = 0; index < PASS_LIMIT + 2; index += 1) {
      await h.submit(`n${index}@mail.example`);
      if (index % 9 === 8) h.clock.advance(MINUTE);
    }
    await h.cron();
    assert.equal(calls.length, PASS_LIMIT);
    await h.cron();
    assert.equal(calls.length, PASS_LIMIT + 2);
  });

  test('givenDefaultBudget_whenMoreIsQueued_thenTwentyMailsInADay', async () => {
    const { fetcher, calls } = provider();
    const h = resendHarness(fetcher, { BUDGET_PREFIX_MAIL_DAY: '100' });
    for (let index = 0; index < 24; index += 1) {
      await h.submit(`m${index}@mail.example`);
      if (index % 9 === 8) h.clock.advance(MINUTE);
    }
    for (let pass = 0; pass < 6; pass += 1) await h.cron();
    assert.equal(calls.length, 20);
    assert.equal(h.db.count('email_outbox', "status = 'pending' AND last_error_code = 'budget_exhausted'"), 4);
  });
});

// ==================== NOTHING OF IT IN A LOG ====================

describe('logs', () => {
  test('givenProviderErrorsQuotingTheMail_whenLogged_thenNoAddressTokenKeyOrProviderText', async () => {
    const quoted = (body: Record<string, unknown>) => `Invalid mail to ${String(body.to)}: ${String(body.text)} ${KEY}`;
    const bodies: Record<string, unknown>[] = [];
    const statuses = [500, 422, 401, 429];
    const fetcher = (async (_url: unknown, init: RequestInit = {}) => {
      const body = JSON.parse(String(init.body)) as Record<string, unknown>;
      bodies.push(body);
      return error(statuses.shift() ?? 500, 'provider-sentinel', quoted(body));
    }) as typeof fetch;
    const console_: string[] = [];
    const methods = ['log', 'info', 'warn', 'error', 'debug'] as const;
    const saved = methods.map((name) => console[name]);
    for (const name of methods) console[name] = (...args: unknown[]) => { console_.push(args.map(String).join(' ')); };
    const h = resendHarness(fetcher);
    try {
      for (const name of ['one', 'two', 'three', 'four']) await h.submit(`log-${name}-${toBase64Url(randomBytes(4)).toLowerCase().replace(/[^a-z0-9]/g, 'x')}@mail.example`);
      for (let round = 0; round < 6; round += 1) {
        await h.cron();
        h.clock.advance(HOUR);
      }
    } finally {
      methods.forEach((name, index) => { console[name] = saved[index]!; });
    }
    assert.ok(bodies.length >= 4);
    assert.deepEqual(console_, []);
    const tokens = bodies.flatMap((body) => String(body.text).match(/#token=([A-Za-z0-9._-]+)/g) ?? []).map((match) => match.slice(7));
    assert.ok(tokens.length > 0);
    for (const line of h.logs) {
      for (const secret of ['@', KEY, String(h.env.PROVIDER_EVENTS_KEY), 'provider-sentinel', 'Invalid mail', ...tokens]) assert.ok(!line.includes(secret), 'a log line holds an address, a token, a key or the provider\'s text');
    }
  });
});
