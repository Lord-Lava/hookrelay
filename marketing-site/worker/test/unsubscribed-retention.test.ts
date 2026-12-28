// An unsubscribed entry is deleted after one day (the maintainer's decision of 2026-12-27; it was 30 days).
// What used to find the entry in those weeks has to work without it: a repeated click, a mail client's
// one-click unsubscribe, a new sign-up, a bounce or complaint, the outbox and a restore.
import assert from 'node:assert/strict';
import { describe, test } from 'node:test';
import { managePage } from '../../src/content/waitlist.ts';
import { DAY, HOUR, loadConfig, MINUTE } from '../src/config.ts';
import { suppressAddress } from '../src/ops.ts';
import { applyAfterRestore, checkRestorePoint, exportForRestore } from '../src/restore.ts';
import { DAILY_CRON } from '../src/scheduled.ts';
import { bodyOf, forgedLink, Harness, T0, type CapturedMail } from './harness.ts';
import { rewind, snapshot } from './timetravel.ts';

const EMAIL = 'leaves@mail.example';
/** The daily cleanup's time of day. */
const [minute, hour] = DAILY_CRON.split(' ').map(Number) as [number, number];
const nextCleanup = (after: number) => {
  const today = after - (after % DAY) + hour * HOUR + minute * MINUTE;
  return today > after ? today : today + DAY;
};

const oneClick = (h: Harness, token: string) =>
  h.fetch(h.request(`/api/v1/waitlist/unsubscribe/${token}`, { body: 'List-Unsubscribe=One-Click', headers: { 'Content-Type': 'application/x-www-form-urlencoded' } }));

/** Runs every daily cleanup until `until`, as Cloudflare's cron does. */
async function live(h: Harness, until: number): Promise<void> {
  for (let next = nextCleanup(h.clock.now); next <= until; next = nextCleanup(next)) {
    h.clock.now = next;
    await h.cron(DAILY_CRON);
  }
  h.clock.now = until;
}

async function joined(h: Harness): Promise<CapturedMail> {
  assert.equal((await h.submit(EMAIL, { extra: { designPartnerContact: true } })).status, 202);
  assert.equal((await h.confirmLatest()).httpStatus, 200);
  return (await h.captured()).at(-1)!;
}

/** An entry that unsubscribed and is deleted: two days later. Returns the links of its mail. */
async function gone(h: Harness): Promise<CapturedMail> {
  const mail = await joined(h);
  h.clock.advance(HOUR);
  assert.equal((await oneClick(h, mail.oneClickToken!)).status, 200);
  await live(h, h.clock.now + 2 * DAY);
  assert.equal(h.db.count('waitlist_entry'), 0);
  return mail;
}

// ==================== HOW LONG ====================

describe('how long an unsubscribed entry stays', () => {
  test('givenUnsubscribeAtAnyTimeOfTheDay_whenTheDailyCleanupsRun_thenKeptOneDayAndGoneBeforeTwo', async () => {
    let longest = 0;
    for (const at of [0, 1, 3 * HOUR + 16 * MINUTE, 3 * HOUR + 17 * MINUTE, 3 * HOUR + 17 * MINUTE + 1, 12 * HOUR, DAY - 1]) {
      const h = new Harness();
      await joined(h);
      h.clock.now = T0 - (T0 % DAY) + DAY + at;
      const left = h.clock.now;
      await h.post('/api/v1/waitlist/unsubscribe', { manageToken: await h.link('manage') });
      let deleted = left;
      while (h.db.count('waitlist_entry') > 0) {
        deleted = nextCleanup(deleted);
        h.clock.now = deleted;
        await h.cron(DAILY_CRON);
      }
      assert.ok(deleted - left >= DAY && deleted - left < 2 * DAY, `${at}: ${(deleted - left) / HOUR} hours`);
      for (const table of ['consent_event', 'follow_up_answer', 'confirmation_token', 'follow_up_token', 'email_outbox']) assert.equal(h.db.count(table), 0, table);
      longest = Math.max(longest, deleted - left);
    }
    assert.ok(longest > 2 * DAY - MINUTE, 'the longest time really comes close to two days');
  });

  test('givenThePeriodsOfTheConfiguration_whenTheManagePageIsRead_thenItPromisesNothingShorter', async () => {
    const { retention } = await loadConfig(new Harness().env);
    // The setting and the time to the next cleanup.
    assert.equal((retention.unsubscribedMs + DAY) / DAY, 2);
    // The coded record: its period and the time to the next cleanup; then the database's own history of it.
    assert.equal((retention.ledgerWithdrawalMs + DAY + retention.timeTravelMs) / DAY, 16);
    for (const copy of [managePage.unsubscribeAsk, managePage.unsubscribed]) assert.match(copy.text, /within about two days/);
    assert.match(managePage.eraseAsk.text, /coded record without your address stays for up to about 16 days/);
    // Beside both answers: the database's history, the coded record and the longer one of a suppressed address.
    assert.equal(retention.timeTravelMs / DAY, 7);
    assert.equal(retention.suppressedMonths, 12);
    for (const promise of [/For 7 more days/, /up to about 16 days/, /“do not email” record stays for up to about a year/]) assert.match(managePage.traces.text, promise);
  });

  test('givenAnErasure_whenItsTracesAreCompared_thenThePageDoesNotPromiseMore', async () => {
    const h = new Harness();
    const mail = await joined(h);
    await suppressAddress(h.db, await loadConfig(h.env), EMAIL, h.clock.now);
    await h.post('/api/v1/waitlist/erasure', { manageToken: mail.manageToken });
    assert.deepEqual(h.db.rows('withdrawal_ledger').map((row) => row.kind).sort(), ['erased', 'suppressed']);
    // So no text may say that every record goes, or that all data is deleted.
    const texts = Object.values(managePage).map((copy) => copy.text);
    for (const text of texts) assert.doesNotMatch(text, /every record|all (?:your )?data|your data is deleted/i);
  });
});

// ==================== WITHOUT THE ENTRY ====================

describe('after the entry is gone', () => {
  test('givenLinksOfADeletedEntry_whenUsed_thenACalmAnswerAndNothingWritten', async () => {
    const h = new Harness();
    const mail = await gone(h);
    const ledger = JSON.stringify(h.db.rows('withdrawal_ledger'));
    for (const path of ['/api/v1/waitlist/unsubscribe', '/api/v1/waitlist/design-partner-withdrawal']) {
      const response = await h.post(path, { manageToken: mail.manageToken });
      assert.equal(response.status, 200, path);
      assert.deepEqual(await bodyOf(response), { status: 'already-deleted' });
    }
    // A mail client gets a success too (RFC 8058), however often it repeats the request.
    for (let index = 0; index < 2; index += 1) assert.equal((await oneClick(h, mail.oneClickToken!)).status, 200);
    assert.deepEqual(await bodyOf(await h.post('/api/v1/waitlist/erasure', { manageToken: mail.manageToken })), { status: 'erased' });
    assert.equal(JSON.stringify(h.db.rows('withdrawal_ledger')), ledger);
    assert.equal(h.db.count('waitlist_entry'), 0);
  });

  test('givenForgedLinkOfADeletedEntry_whenUsed_thenStillInvalid', async () => {
    const h = new Harness();
    const mail = await gone(h);
    assert.equal((await h.post('/api/v1/waitlist/unsubscribe', { manageToken: forgedLink(mail.manageToken!) })).status, 400);
    assert.equal((await h.post('/api/v1/waitlist/unsubscribe', { manageToken: mail.oneClickToken })).status, 400);
    assert.equal((await oneClick(h, mail.manageToken!)).status, 400);
  });

  test('givenPersonWhoJoinsAgain_whenAnOldLinkIsUsed_thenTheAnswerDoesNotClaimAnUnsubscribe', async () => {
    const h = new Harness();
    const old = await gone(h);
    const again = await joined(h);
    assert.equal(h.entry()!.status, 'confirmed', 'an ordinary new sign-up, its confirmation mail sent beside the held ledger row');
    assert.notEqual(again.manageToken, old.manageToken);
    assert.deepEqual(await bodyOf(await h.post('/api/v1/waitlist/unsubscribe', { manageToken: old.manageToken })), { status: 'already-deleted' });
    assert.equal(h.entry()!.status, 'confirmed');
    assert.deepEqual(await bodyOf(await h.post('/api/v1/waitlist/unsubscribe', { manageToken: again.manageToken })), { status: 'unsubscribed' });
  });

  test('givenBounceOrComplaintAfterTheDeletion_whenReported_thenTheAddressGetsNoMailWhenItIsEnteredAgain', async () => {
    const h = new Harness();
    await gone(h);
    const mails = (await h.captured()).length;
    await suppressAddress(h.db, await loadConfig(h.env), EMAIL, h.clock.now);
    assert.equal((await h.submit(EMAIL)).status, 202);
    await h.cron();
    assert.equal((await h.captured()).length, mails);
  });

  test('givenRejoinWithinTheDay_whenTheCleanupRuns_thenThePendingRejoinStays', async () => {
    const h = new Harness();
    await joined(h);
    await h.post('/api/v1/waitlist/unsubscribe', { manageToken: await h.link('manage') });
    h.clock.advance(23 * HOUR);
    await h.submit(EMAIL);
    await live(h, h.clock.now + 2 * DAY);
    assert.equal(h.entry()!.status, 'pending');
  });
});

// ==================== A RESTORE ====================

describe('a restore after the entry is gone', () => {
  /** Restores to `copy`, taken at `point`, as the tool does; its own checks come first. */
  async function restore(h: Harness, copy: ReturnType<typeof snapshot>, point: number): Promise<void> {
    const config = await loadConfig(h.env);
    checkRestorePoint(point, 0, h.clock.now, config.retention.timeTravelMs);
    const exported = await exportForRestore(h.db, h.clock.now);
    rewind(h.db, copy);
    await applyAfterRestore(h.db, config, exported, point, h.clock.now);
  }

  const cases: [string, number, number][] = [
    // [the case, the restore point after the sign-up, the restore after the unsubscribe], the unsubscribe 2 hours after the sign-up
    ['a point before the unsubscribe, a day later', HOUR, 2 * DAY],
    ['a point before the unsubscribe, as late as Time Travel allows', HOUR, 7 * DAY - 2 * HOUR],
    ['a point between the unsubscribe and the deletion', 3 * HOUR, 3 * DAY],
  ];
  for (const [name, pointAfter, restoreAfter] of cases) {
    test(`givenDeletedUnsubscribedEntry_whenRestored_thenThePersonIsNotBack (${name})`, async () => {
      const h = new Harness();
      const mail = await joined(h);
      const start = h.clock.now;
      const point = start + pointAfter;
      let copy: ReturnType<typeof snapshot> | undefined;
      const events: [number, () => Promise<void>][] = [
        [point, async () => { copy = snapshot(h.db); }],
        [start + 2 * HOUR, async () => { await h.post('/api/v1/waitlist/unsubscribe', { manageToken: mail.manageToken }); }],
      ];
      for (const [at, act] of events.sort(([a], [b]) => a - b)) {
        await live(h, at);
        await act();
      }
      await live(h, start + 2 * HOUR + restoreAfter);
      assert.equal(h.db.count('waitlist_entry'), 0, 'gone before the restore');
      assert.equal(copy === undefined, false);
      await restore(h, copy!, point);
      assert.equal(h.db.count('waitlist_entry'), 0, 'and gone after it');
      assert.equal(h.db.count('consent_event') + h.db.count('email_outbox'), 0);
      const mails = (await h.captured()).length;
      await h.cron();
      assert.equal((await h.captured()).length, mails);
      assert.deepEqual(await bodyOf(await h.post('/api/v1/waitlist/unsubscribe', { manageToken: mail.manageToken })), { status: 'already-deleted' });
    });
  }

  test('givenPersonWhoJoinedAgainAfterThePoint_whenRestoredToBeforeTheUnsubscribe_thenTheOldSubscriptionDoesNotReturn', async () => {
    const h = new Harness();
    await joined(h);
    h.clock.advance(HOUR);
    const point = h.clock.now;
    const copy = snapshot(h.db);
    h.clock.advance(HOUR);
    await h.post('/api/v1/waitlist/unsubscribe', { manageToken: await h.link('manage') });
    await live(h, h.clock.now + 2 * DAY);
    await joined(h);
    h.clock.advance(HOUR);
    await restore(h, copy, point);
    assert.equal(h.db.count('waitlist_entry'), 0, 'a restore loses what came after its point; it never revives what was ended');
  });
});
