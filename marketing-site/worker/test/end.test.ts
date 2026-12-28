// The end of the waitlist (ADR-042, amendment "the end of the waitlist"), on the injected clock: when it
// comes, what stops, what keeps working, and that nothing of a person is left or comes back. The dates come from
// src/config/waitlist-end.json; no test depends on the day it runs.
import assert from 'node:assert/strict';
import { describe, test } from 'node:test';
import { listedWaitlistEnd, parseWaitlistEnd } from '../../src/config/waitlist-end.ts';
import { ROUTES } from '../src/app.ts';
import { DAY, HOUR, loadConfig, MINUTE } from '../src/config.ts';
import { TEST_TIME_HEADER } from '../src/end.ts';
import { queueBetaUpdate, suppressAddress, updateCapacity } from '../src/ops.ts';
import { applyAfterRestore, exportForRestore } from '../src/restore.ts';
import { DAILY_CRON } from '../src/scheduled.ts';
import { bodyOf, forgedLink, Harness, type CapturedMail, type HarnessOptions } from './harness.ts';
import { signedEvent } from './provider.ts';
import { rewind, snapshot } from './timetravel.ts';

const end = parseWaitlistEnd(listedWaitlistEnd)!;
const EMAIL = 'late@mail.example';
/** The tables whose rows name, hash or count a person. */
const PERSONAL = ['waitlist_entry', 'consent_event', 'confirmation_token', 'follow_up_token', 'follow_up_answer', 'email_outbox', 'idempotency_record', 'rate_counter', 'withdrawal_ledger', 'captured_mail'];

/** A Worker whose clock decides, as on production, set to `now`. */
function at(now: number, options: HarnessOptions = {}): Harness {
  const h = new Harness({ ...options, env: { END_TEST_HEADER: undefined, ...options.env } });
  h.clock.now = now;
  return h;
}

const manage = (h: Harness, path: string, token: string, headers: Record<string, string> = {}) => h.post(`/api/v1/waitlist/${path}`, { manageToken: token }, headers);
const oneClick = (h: Harness, token: string) =>
  h.fetch(h.request(`/api/v1/waitlist/unsubscribe/${token}`, { body: 'List-Unsubscribe=One-Click', headers: { 'Content-Type': 'application/x-www-form-urlencoded' } }));
const left = (h: Harness) => Object.fromEntries(PERSONAL.map((table) => [table, h.db.count(table)] as const).filter(([, count]) => count > 0));

async function joined(h: Harness, email = EMAIL): Promise<CapturedMail> {
  assert.equal((await h.submit(email, { extra: { designPartnerContact: true } })).status, 202);
  const mail = (await h.captured()).at(-1)!;
  assert.equal((await h.post('/api/v1/waitlist/confirmations', { token: mail.confirmToken })).status, 200);
  return mail;
}

/** Counts every statement the Worker prepares from now on. */
function countStatements(h: Harness): () => number {
  let statements = 0;
  const prepare = h.db.prepare.bind(h.db);
  h.db.prepare = (query: string) => { statements += 1; return prepare(query); };
  return () => statements;
}

// ==================== SIGN-UPS ====================

describe('new sign-ups', () => {
  test('givenTheLastMillisecond_whenSubmitting_thenAcceptedAndAtTheBoundaryClosed', async () => {
    assert.equal((await at(end.signUpsEnd - 1).submit(EMAIL)).status, 202);
    assert.equal((await at(end.signUpsEnd).submit(EMAIL)).status, 410);
  });

  test('givenTheEnd_whenSubmittingFromAnyCountry_thenGoneAndNothingReadOrStored', async () => {
    for (const country of [undefined, 'AQ', null]) {
      const h = at(end.signUpsEnd + 30 * DAY);
      const statements = countStatements(h);
      const response = await h.submit(EMAIL, country === undefined ? {} : { country });
      assert.equal(response.status, 410);
      const { requestId: _id, ...problem } = await bodyOf(response);
      assert.deepEqual(problem, { type: 'about:blank', title: 'Gone', status: 410, code: 'waitlist-closed' });
      assert.equal(statements(), 0);
      assert.equal((h.env.RL_SUBMIT as unknown as { calls: number }).calls, 0);
      assert.deepEqual(left(h), {});
    }
  });

  test('givenTheTestSettingAndNoTestTime_whenSubmittingAfterTheEnd_thenOpen', async () => {
    const h = at(end.deletedBy + 400 * DAY, { env: { END_TEST_HEADER: 'on' } });
    assert.equal((await h.submit(EMAIL)).status, 202);
  });
});

// ==================== CONFIRMATIONS ====================

describe('confirmations of earlier sign-ups', () => {
  test('givenSignUpInTheLastMoment_whenConfirmed_thenPossibleForExactly48HoursMore', async () => {
    for (const [after, status] of [[48 * HOUR - 1, 200], [48 * HOUR, 410]] as const) {
      const h = at(end.signUpsEnd - 1);
      await h.submit(EMAIL);
      const token = await h.latestConfirmToken();
      h.clock.now = end.signUpsEnd - 1 + after;
      assert.equal((await h.post('/api/v1/waitlist/confirmations', { token })).status, status, String(after));
      assert.ok(h.clock.now <= end.confirmationsEnd);
    }
  });
});

// ==================== MAIL ====================

describe('mail', () => {
  test('givenQueuedMailOfBothKinds_whenTheEndComes_thenAllCancelledAndNoneSent', async () => {
    const h = at(end.signUpsEnd - HOUR);
    await joined(h);
    await queueBetaUpdate(h.db, 'beta-update-t1-placeholder', h.clock.now);
    h.db.sqlite.exec(`UPDATE email_outbox SET next_attempt_at = ${end.signUpsEnd} WHERE status = 'pending'`);
    (h.deps as { dispatchAfterResponse?: boolean }).dispatchAfterResponse = false;
    await h.submit('waiting@mail.example');
    const sent = (await h.captured()).length;
    assert.equal(h.db.count('email_outbox', "status = 'pending'"), 2);
    h.clock.now = end.signUpsEnd;
    await h.cron();
    assert.equal((await h.captured()).length, sent);
    assert.equal(h.db.count('email_outbox', "status = 'cancelled' AND params_ciphertext IS NULL"), 2);
    assert.match(h.logs.at(-1)!, /"counts":\{"ended":2\}/);
  });

  test('givenEndReachedBetweenTheSubmissionAndItsMail_whenDispatched_thenNotSent', async () => {
    const h = at(end.signUpsEnd - 1);
    // The clock passes the end while the submission is stored.
    const batch = h.db.batch.bind(h.db);
    h.db.batch = async (statements) => { const results = await batch(statements); h.clock.now = end.signUpsEnd; return results; };
    assert.equal((await h.submit(EMAIL)).status, 202);
    assert.equal((await h.captured()).length, 0);
    assert.equal(h.db.rows('email_outbox')[0]!.status, 'cancelled');
  });

  test('givenAMailingNearTheEnd_whenItsRoomIsCounted_thenOnlyTheDaysBeforeTheEnd', async () => {
    const room = async (now: number) => { const h = at(now); return updateCapacity(h.db, await loadConfig(h.env), now); };
    const whole = await room(end.signUpsEnd - 60 * DAY);
    assert.equal(await room(end.signUpsEnd - 14 * DAY), whole);
    assert.equal(await room(end.signUpsEnd - 7 * DAY), whole / 2);
    assert.equal(await room(end.signUpsEnd - HOUR), 0);
    assert.equal(await room(end.signUpsEnd + DAY), 0, 'the send tool then refuses');
  });
});

// ==================== WITHDRAWING ====================

describe('withdrawing after the end', () => {
  test('givenLinksOfTheLastMail_whenUsedAnyTimeLater_thenAlwaysACalmSuccess', async () => {
    const h = at(end.signUpsEnd - 1);
    const mail = await joined(h);
    // Between the end and the deletion the entry is there and is really ended.
    h.clock.now = end.signUpsEnd + DAY;
    assert.deepEqual(await bodyOf(await manage(h, 'design-partner-withdrawal', mail.manageToken!)), { status: 'design-partner-withdrawn' });
    assert.deepEqual(await bodyOf(await oneClick(h, mail.oneClickToken!)), { status: 'unsubscribed' });
    // Thirty days after the last mail, and long after that, without the database.
    h.clock.now = end.deletionStarts;
    await h.cron(DAILY_CRON);
    for (const [later, databaseGone] of [[end.storageEnds, false], [end.deletedBy, false], [end.signUpsEnd + 30 * DAY, true], [end.signUpsEnd + 400 * DAY, true]] as const) {
      h.clock.now = later;
      if (databaseGone) h.db.prepare = () => { throw new Error('no such database'); };
      assert.deepEqual(await bodyOf(await oneClick(h, mail.oneClickToken!)), { status: 'already-deleted' });
      assert.deepEqual(await bodyOf(await manage(h, 'unsubscribe', mail.manageToken!)), { status: 'already-deleted' });
      assert.deepEqual(await bodyOf(await manage(h, 'design-partner-withdrawal', mail.manageToken!)), { status: 'already-deleted' });
      assert.deepEqual(await bodyOf(await manage(h, 'erasure', mail.manageToken!)), { status: 'erased' });
      assert.deepEqual(left(h), {}, 'nothing new is stored, not even a counter');
    }
  });

  test('givenFirstCleanupFailed_whenALinkIsUsed_thenTheAnswerFollowsTheFactsAndTheEntryIsReallyEnded', async () => {
    const h = at(end.signUpsEnd - 1);
    const mail = await joined(h);
    h.clock.now = end.storageEnds;
    assert.deepEqual(await bodyOf(await manage(h, 'design-partner-withdrawal', mail.manageToken!)), { status: 'design-partner-withdrawn' });
    assert.deepEqual(await bodyOf(await oneClick(h, mail.oneClickToken!)), { status: 'unsubscribed' });
    assert.equal(h.entry()!.status, 'unsubscribed');
    assert.deepEqual(await bodyOf(await manage(h, 'erasure', mail.manageToken!)), { status: 'erased' });
    assert.equal(h.db.count('waitlist_entry'), 0);
    assert.deepEqual(await bodyOf(await oneClick(h, mail.oneClickToken!)), { status: 'already-deleted' });
  });

  test('givenDatabaseThatDoesNotAnswer_whenALinkIsUsed_thenDeletedIsSaidOnlyAfterThePromisedMoment', async () => {
    const h = at(end.signUpsEnd - 1);
    const mail = await joined(h);
    h.db.prepare = () => { throw new Error('no answer'); };
    h.clock.now = end.deletedBy - 1;
    assert.equal((await oneClick(h, mail.oneClickToken!)).status, 503);
    h.clock.now = end.deletedBy;
    assert.deepEqual(await bodyOf(await oneClick(h, mail.oneClickToken!)), { status: 'already-deleted' });
  });

  test('givenForgedLinkOrWrongBody_whenUsedWithoutTheDatabase_thenStillRefused', async () => {
    const h = at(end.signUpsEnd - 1);
    const mail = await joined(h);
    h.clock.now = end.deletedBy;
    const forged = forgedLink(mail.manageToken!);
    for (const [path, token] of [['unsubscribe', forged], ['erasure', mail.oneClickToken!], ['design-partner-withdrawal', 'm1.1.x']] as const) assert.equal((await manage(h, path, token)).status, 400, path);
    assert.equal((await oneClick(h, mail.manageToken!)).status, 400);
    assert.equal((await h.fetch(h.request(`/api/v1/waitlist/unsubscribe/${mail.oneClickToken}`, { body: 'x=1', headers: { 'Content-Type': 'application/x-www-form-urlencoded' } }))).status, 400);
    assert.equal((await h.post('/api/v1/waitlist/confirmations', { token: mail.confirmToken })).status, 410);
    assert.equal((await h.post('/api/v1/waitlist/follow-up', { followUpToken: mail.confirmToken, formVersion: 'f1' })).status, 410);
  });

  test('givenRouteTable_whenRead_thenEveryRouteThatStoresHasAnAnswerWithoutTheDatabase', () => {
    assert.deepEqual(ROUTES.filter((route) => route.afterStorage === undefined).map((route) => route.name), ['waitlist.submit', 'health']);
  });

  test('givenLateBounceNotice_whenReceivedAfterTheDeletion_thenAcknowledgedAndNotStored', async () => {
    const key = `whsec_${Buffer.alloc(24, 7).toString('base64')}`;
    const h = at(end.deletedBy + DAY, { env: { MAIL_TRANSPORT: 'resend', RESEND_API_KEY: `re_test_${'k'.repeat(24)}`, RESEND_BASE_URL: 'http://127.0.0.1:9', PROVIDER_EVENTS_KEY: key } });
    const statements = countStatements(h);
    const { SENDER_ADDRESS } = await import('../src/mail.ts');
    const event = signedEvent(key, { type: 'email.complained', data: { from: SENDER_ADDRESS, to: [EMAIL] } }, h.clock.now);
    assert.equal((await h.fetch(h.request('/api/v1/provider-events', { body: event.body, headers: event.headers }))).status, 200);
    assert.equal((await h.fetch(h.request('/api/v1/provider-events', { body: event.body, headers: { ...event.headers, 'svix-signature': 'v1,AAAA' } }))).status, 401);
    assert.equal(statements(), 0);
  });
});

// ==================== THE DELETION ====================

/** An entry in every state, tokens, answers, queued and sent mail, counters and ledger rows of every kind. */
async function everyKindOfRow(h: Harness): Promise<void> {
  const config = await loadConfig(h.env);
  await joined(h, 'confirmed@mail.example');
  await joined(h, 'erased@mail.example');
  await manage(h, 'erasure', (await h.captured()).at(-1)!.manageToken!);
  await joined(h, 'unsubscribed@mail.example');
  await oneClick(h, (await h.captured()).at(-1)!.oneClickToken!);
  await suppressAddress(h.db, config, 'bounced@mail.example', h.clock.now);
  const { followUpToken } = await (async () => {
    await h.submit('answered@mail.example');
    return bodyOf(await h.post('/api/v1/waitlist/confirmations', { token: (await h.captured()).at(-1)!.confirmToken }));
  })();
  await h.post('/api/v1/waitlist/follow-up', { followUpToken, formVersion: 'f1', useCase: 'exploring' });
  await h.submit('pending@mail.example');
}

describe('the deletion', () => {
  test('givenRowsOfEveryKindWithLongPeriods_whenTheFirstCleanupOfTheDeletionRuns_thenNothingOfAPersonIsLeft', async () => {
    const h = at(end.signUpsEnd - HOUR);
    await everyKindOfRow(h);
    assert.deepEqual(Object.keys(left(h)).sort(), [...PERSONAL].sort(), 'a row in every table');
    // No row ends by its own period: only the deletion can take it.
    const far = end.deletedBy + 1000 * DAY;
    h.db.sqlite.exec(`UPDATE waitlist_entry SET purge_after = ${far}; UPDATE captured_mail SET captured_at = ${far};`);
    for (const table of ['confirmation_token', 'follow_up_token', 'idempotency_record', 'rate_counter', 'withdrawal_ledger']) h.db.sqlite.exec(`UPDATE ${table} SET expires_at = ${far}`);
    const all = left(h);
    h.clock.now = end.deletionStarts - 1;
    await h.cron(DAILY_CRON);
    assert.deepEqual(left(h), all, 'untouched a millisecond earlier');
    h.clock.now = end.deletionStarts;
    await h.cron(DAILY_CRON);
    assert.deepEqual(left(h), {});
    assert.ok(h.db.count('funnel_daily') > 0, 'the daily totals name nobody');
  });

  test('givenConfirmedEntryWithTwelveMonths_whenItsLastDaysPass_thenGoneBeforeThePromisedMomentAlsoWhenOneCleanupFails', async () => {
    for (const failing of [false, true]) {
      const h = at(end.signUpsEnd - 1);
      await joined(h);
      assert.ok(Number(h.entry()!.purge_after) > end.deletedBy);
      const [minute, hour] = DAILY_CRON.split(' ').map(Number) as [number, number];
      const runs = [1, 0].map((daysBefore) => end.deletedBy - (end.deletedBy % DAY) - daysBefore * DAY + hour * HOUR + minute * MINUTE);
      for (const run of failing ? runs.slice(1) : runs) {
        h.clock.now = run;
        await h.cron(DAILY_CRON);
      }
      assert.ok(h.clock.now < end.deletedBy);
      assert.deepEqual(left(h), {});
    }
  });

  test('givenClicksBetweenTheTwoCleanups_whenTheSecondRuns_thenTheirCountersAreGoneAndLaterOnesAreNeverWritten', async () => {
    const h = at(end.signUpsEnd - 1);
    const mail = await joined(h);
    h.clock.now = end.deletionStarts;
    await h.cron(DAILY_CRON);
    h.clock.now = end.storageEnds - 1;
    assert.equal((await oneClick(h, mail.oneClickToken!)).status, 200);
    assert.deepEqual(Object.keys(left(h)), ['rate_counter']);
    h.clock.now = end.deletedBy - HOUR;
    await h.cron(DAILY_CRON);
    assert.deepEqual(left(h), {});
    assert.equal((await oneClick(h, mail.oneClickToken!)).status, 200);
    assert.deepEqual(left(h), {});
  });

  test('givenDatabaseDeletedByHand_whenTheMinuteCronRuns_thenItDoesNotAskForIt', async () => {
    const h = at(end.storageEnds);
    const statements = countStatements(h);
    await h.cron();
    assert.equal(statements(), 0);
    assert.match(h.logs.at(-1)!, /"route":"cron:ended","outcome":"skipped"/);
  });
});

// ==================== WRONG DATES AND CLOCKS ====================

/** A Worker with other end dates than the repository's, past every check of the file: only the deletion's own guards are left. */
async function withDates(h: Harness, signUpsEnd: number, deletionStarts: number): Promise<void> {
  const config = await loadConfig(h.env);
  config.end = { ...end, signUpsEnd, confirmationsEnd: signUpsEnd + 48 * HOUR, deletionStarts, storageEnds: deletionStarts + DAY, deletedBy: deletionStarts + 2 * DAY };
}

describe('the guards of the deletion', () => {
  test('givenWrongPastDates_whenTheDailyCleanupRuns_thenOnlyTheOrdinaryCleanupAndAnErrorInTheLog', async () => {
    const h = at(end.signUpsEnd - 60 * DAY);
    const mail = await joined(h);
    await joined(h, 'old@mail.example');
    h.db.sqlite.exec(`UPDATE waitlist_entry SET purge_after = ${h.clock.now} WHERE id = (SELECT max(id) FROM waitlist_entry)`);
    const stays = left(h);
    await withDates(h, end.signUpsEnd - 365 * DAY, end.deletionStarts - 365 * DAY);
    await h.cron(DAILY_CRON);
    assert.equal(h.db.count('waitlist_entry'), 1, 'an entry whose own period is over still goes');
    assert.equal(h.db.count('rate_counter'), stays.rate_counter);
    const line = JSON.parse(h.logs.at(-1)!) as { outcome: string; counts: Record<string, number> };
    assert.equal(line.outcome, 'error');
    assert.deepEqual([line.counts.deletion_refused, line.counts.error, line.counts.waitlist_entry], [1, 1, 1]);
    // And whoever is left can still withdraw.
    const [id] = h.db.rows('waitlist_entry').map((row) => String(row.id));
    if (mail.manageToken!.includes(id!)) assert.deepEqual(await bodyOf(await oneClick(h, mail.oneClickToken!)), { status: 'unsubscribed' });
    else assert.deepEqual(await bodyOf(await oneClick(h, (await h.captured()).at(-1)!.oneClickToken!)), { status: 'unsubscribed' });
  });

  test('givenAnEntryOfTheVeryEnd_whenTheDeletionStarts_thenOneMillisecondDecides', async () => {
    for (const [created, count] of [[end.signUpsEnd - 1, 0], [end.signUpsEnd, 1]] as const) {
      const h = at(end.signUpsEnd - 1);
      await joined(h);
      h.db.sqlite.exec(`UPDATE waitlist_entry SET created_at = ${created}, updated_at = ${end.signUpsEnd}`);
      h.clock.now = end.deletionStarts;
      await h.cron(DAILY_CRON);
      assert.equal(h.db.count('waitlist_entry'), count);
    }
  });

  const lastRun = (h: Harness) => {
    const { outcome, counts } = JSON.parse(h.logs.at(-1)!) as { outcome: string; counts: Record<string, number> };
    return { outcome, waits: counts.deletion_waits, refused: counts.deletion_refused, error: counts.error };
  };
  const QUIET = { outcome: 'ok', waits: undefined, refused: undefined, error: undefined };

  for (const [name, worker, cron] of [
    ["the Worker's", end.deletionStarts, end.deletionStarts - DAY],
    ["the scheduler's", end.deletionStarts - DAY, end.deletionStarts],
    ["the Worker's, the scheduler naming no time", end.deletionStarts, Number.NaN],
    ["the Worker's, the scheduler naming an endless time", end.deletionStarts, Number.POSITIVE_INFINITY],
    ["the Worker's, the scheduler naming nothing", end.deletionStarts, undefined as unknown as number],
  ] as const) {
    test(`givenOneClockAhead_whenTheDailyCleanupRuns_thenNothingExtraIsDeletedAndTheLogSaysThatItWaits (${name})`, async () => {
      const h = at(end.signUpsEnd - 1);
      await joined(h);
      h.clock.now = worker;
      await h.worker.scheduled({ cron: DAILY_CRON, scheduledTime: cron }, h.env, h.ctx());
      assert.equal(h.db.count('waitlist_entry'), 1);
      assert.deepEqual(lastRun(h), { outcome: 'error', waits: 1, refused: undefined, error: 1 });
      h.clock.now = end.deletionStarts;
      await h.cron(DAILY_CRON);
      assert.deepEqual(left(h), {}, 'both clocks agree');
      assert.deepEqual(lastRun(h), QUIET);
    });
  }

  test('givenEntryCreatedAfterTheEnd_whenTheCleanupRunsOnAnyDayFromTheEndOn_thenTheContradictionIsAnErrorAtOnce', async () => {
    const h = at(end.signUpsEnd - 1);
    await joined(h);
    h.db.sqlite.exec(`UPDATE waitlist_entry SET created_at = ${end.signUpsEnd}, updated_at = ${end.signUpsEnd}`);
    h.clock.now = end.signUpsEnd - 1;
    await h.cron(DAILY_CRON);
    assert.deepEqual(lastRun(h), QUIET, 'before the end nobody can tell');
    for (const now of [end.signUpsEnd, end.signUpsEnd + DAY, end.deletionStarts - 1, end.deletionStarts]) {
      h.clock.now = now;
      await h.cron(DAILY_CRON);
      assert.deepEqual(lastRun(h), { outcome: 'error', waits: undefined, refused: 1, error: 1 });
      assert.equal(h.db.count('waitlist_entry'), 1);
    }
  });

  test('givenOrdinaryDaysBetweenTheEndAndTheDeletion_whenTheCleanupRuns_thenNoError', async () => {
    const h = at(end.signUpsEnd - 1);
    await joined(h);
    for (const now of [end.signUpsEnd, end.deletionStarts - 1]) {
      h.clock.now = now;
      await h.cron(DAILY_CRON);
      assert.deepEqual(lastRun(h), QUIET);
    }
  });
});

// ==================== A RESTORE ====================

describe('a restore around the deletion', () => {
  test('givenPointBeforeTheDeletion_whenRestoredAfterIt_thenNobodyIsBackEvenWithoutALedgerRow', async () => {
    const h = at(end.signUpsEnd - 1);
    await joined(h);
    h.clock.now = end.deletionStarts - HOUR;
    const point = h.clock.now;
    const copy = snapshot(h.db);
    h.clock.now = end.deletionStarts + 17 * HOUR;
    await h.cron(DAILY_CRON);
    assert.deepEqual(left(h), {}, 'the ledger is gone as well');
    // The last moment at which Time Travel still reaches the point.
    h.clock.now = point + 7 * DAY - 1;
    const exported = await exportForRestore(h.db, h.clock.now);
    rewind(h.db, copy);
    assert.equal(h.db.count('waitlist_entry'), 1);
    await applyAfterRestore(h.db, await loadConfig(h.env), exported, point, h.clock.now);
    assert.deepEqual(left(h), {});
  });

  test('givenRestoreWithoutTheProcedure_whenTheNextDailyCleanupRuns_thenGoneAgainAndNoMailMeanwhile', async () => {
    const h = at(end.signUpsEnd - 1);
    await joined(h);
    const copy = snapshot(h.db);
    h.clock.now = end.deletionStarts;
    await h.cron(DAILY_CRON);
    rewind(h.db, copy);
    h.clock.now = end.deletedBy + DAY;
    const mails = (await h.captured()).length;
    await h.cron();
    assert.equal((await h.captured()).length, mails);
    await h.cron(DAILY_CRON);
    assert.deepEqual(left(h), {});
  });
});

// ==================== THE TEST TIME (PREVIEW AND LOCAL ONLY) ====================

describe('the test time header', () => {
  const time = (now: number) => ({ [TEST_TIME_HEADER]: new Date(now).toISOString() });

  test('givenHeaderOnProductionsClock_whenSent_thenIgnored', async () => {
    const h = at(end.signUpsEnd - 1);
    assert.equal((await h.post('/api/v1/waitlist', h.submission(EMAIL), { 'Idempotency-Key': crypto.randomUUID(), ...time(end.deletedBy) })).status, 202);
    h.clock.now = end.signUpsEnd;
    assert.equal((await h.post('/api/v1/waitlist', h.submission(EMAIL), { 'Idempotency-Key': crypto.randomUUID(), ...time(0) })).status, 410);
  });

  test('givenTheSetting_whenARequestNamesATime_thenOnlyThatRequestReachesTheEnd', async () => {
    // Before and after the real dates alike: the preview can be tested on every day.
    for (const now of [end.signUpsEnd - 90 * DAY, end.deletedBy + 90 * DAY]) {
      const h = at(now, { env: { END_TEST_HEADER: 'on' } });
      const submit = async (headers: Record<string, string>) => (await h.post('/api/v1/waitlist', h.submission(`t-${crypto.randomUUID().slice(0, 8)}@mail.example`), { 'Idempotency-Key': crypto.randomUUID(), ...headers })).status;
      assert.equal(await submit({}), 202);
      assert.equal(await submit(time(end.signUpsEnd - 1)), 202);
      assert.equal(await submit(time(end.signUpsEnd)), 410);
      assert.equal(await submit({ [TEST_TIME_HEADER]: 'soon' }), 202);
      const mail = (await h.captured())[0]!;
      await h.cron(DAILY_CRON);
      assert.ok(h.db.count('waitlist_entry') > 0, 'the cron deletes nothing before its time');
      assert.deepEqual(await bodyOf(await manage(h, 'erasure', mail.manageToken!)), { status: 'erased' });
      const counters = JSON.stringify(h.db.rows('rate_counter'));
      assert.deepEqual(await bodyOf(await manage(h, 'unsubscribe', mail.manageToken!, time(end.storageEnds))), { status: 'already-deleted' });
      assert.equal(JSON.stringify(h.db.rows('rate_counter')), counters);
    }
  });
});
