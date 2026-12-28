// Taking back only the design-partner choice (ADR-042, amendment of step MW.8): the choice and the optional
// answers go, the entry and its other mail stay, a repeated request changes nothing, the consent record shows
// it, and neither a confirmation, an empty box nor a restore brings the choice back.
import assert from 'node:assert/strict';
import { describe, test } from 'node:test';
import { HOUR, loadConfig } from '../src/config.ts';
import { applyAfterRestore, exportForRestore, parseExport, type RestoreCounts } from '../src/restore.ts';
import { bodyOf, forgedLink, Harness } from './harness.ts';
import { rewind, snapshot } from './timetravel.ts';

const ROUTE = '/api/v1/waitlist/design-partner-withdrawal';
const EMAIL = 'partner@mail.example';
const BOTH = 'waitlist+design_partner';

const withdraw = async (h: Harness, token?: string) => h.post(ROUTE, { manageToken: token ?? await h.link('manage') });
const events = (h: Harness) => h.db.rows('consent_event').map((event) => `${String(event.kind)} ${String(event.purposes)} ${String(event.channel)}`);
/** The entry without the stamp of the latest request, which every request writes. */
const entry = (h: Harness) => {
  const { last_request: _stamp, ...rest } = h.entry()!;
  return JSON.stringify(rest);
};

async function pending(h: Harness, designPartnerContact = true): Promise<void> {
  assert.equal((await h.submit(EMAIL, { extra: { designPartnerContact } })).status, 202);
}

/** A confirmed entry with the choice of the form and three saved answers. */
async function confirmed(h: Harness, designPartnerContact = true): Promise<void> {
  await pending(h, designPartnerContact);
  const { followUpToken } = await h.confirmLatest();
  h.clock.advance(60_000);
  assert.equal((await h.post('/api/v1/waitlist/follow-up', { followUpToken, formVersion: 'f1', useCase: 'exploring', monthlyVolume: 'not_live', receiverRegion: 'india' })).status, 204);
  h.clock.advance(60_000);
}

// ==================== THE WITHDRAWAL ====================

describe('the withdrawal of the choice', () => {
  test('givenConfirmedEntryWithChoiceAndAnswers_whenWithdrawn_thenBothGoneAndTheRestOfTheEntryStays', async () => {
    const h = new Harness();
    await confirmed(h);
    const before = h.entry()!;
    assert.equal(before.design_partner_contact, 1);
    const response = await withdraw(h);
    assert.equal(response.status, 200);
    assert.deepEqual(await bodyOf(response), { status: 'design-partner-withdrawn' });
    const after = h.entry()!;
    assert.equal(after.design_partner_contact, 0);
    assert.equal(h.db.count('follow_up_answer'), 0);
    for (const column of ['id', 'status', 'confirmed_at', 'unsubscribed_at', 'manage_epoch', 'purge_after', 'suppressed']) assert.equal(after[column], before[column], column);
    assert.equal(h.db.count('withdrawal_ledger'), 0, 'the ledger is for withdrawals that end the entry');
    assert.deepEqual(events(h).slice(-2), [`follow_up_saved ${BOTH} web_form`, 'follow_up_saved waitlist email_link']);
    assert.equal(Number(h.db.rows('consent_event').at(-1)!.occurred_at), h.clock.now);
  });

  test('givenWithdrawal_whenRepeated_thenSameAnswerAndNothingChanges', async () => {
    const h = new Harness();
    await confirmed(h);
    const token = await h.link('manage');
    const first = await (await withdraw(h, token)).text();
    const [state, recorded] = [entry(h), events(h)];
    h.clock.advance(HOUR);
    const second = await withdraw(h, token);
    assert.equal(second.status, 200);
    assert.equal(await second.text(), first);
    assert.equal(entry(h), state);
    assert.deepEqual(events(h), recorded);
  });

  test('givenNoChoiceAndNoAnswers_whenWithdrawn_thenSameAnswerAndNoEvent', async () => {
    const h = new Harness();
    await pending(h, false);
    await h.confirmLatest();
    const [state, recorded] = [entry(h), events(h)];
    assert.deepEqual(await bodyOf(await withdraw(h)), { status: 'design-partner-withdrawn' }, 'the answer does not say whether there was a choice');
    assert.equal(entry(h), state);
    assert.deepEqual(events(h), recorded);
  });

  test('givenAnswersWithoutTheChoice_whenWithdrawn_thenAnswersDeletedAndRecorded', async () => {
    const h = new Harness();
    await confirmed(h, false);
    await withdraw(h);
    assert.equal(h.db.count('follow_up_answer'), 0);
    assert.deepEqual(events(h).slice(-2), ['follow_up_saved waitlist web_form', 'follow_up_saved waitlist email_link']);
  });

  test('givenPendingEntry_whenWithdrawnBeforeTheConfirmation_thenItConfirmsWithoutTheChoice', async () => {
    const h = new Harness();
    await pending(h);
    assert.equal((await withdraw(h)).status, 200);
    assert.equal(h.entry()!.status, 'pending');
    assert.equal((await h.confirmLatest()).httpStatus, 200, 'the confirmation link still works');
    assert.equal(h.entry()!.design_partner_contact, 0);
    assert.deepEqual(events(h), [`submitted ${BOTH} web_form`, `confirmation_sent ${BOTH} system`, 'submitted waitlist email_link', 'confirmed waitlist email_link']);
  });

  test('givenClockBehindTheSubmission_whenWithdrawn_thenTheWithdrawalStillCountsAsTheLaterEvent', async () => {
    const h = new Harness();
    await pending(h);
    h.clock.advance(-5000); // another Cloudflare location, with a clock a little behind
    await withdraw(h);
    await h.confirmLatest();
    assert.equal(h.entry()!.design_partner_contact, 0);
  });

  test('givenWithdrawnChoice_whenAnEmptyBoxIsSavedLater_thenItStaysWithdrawnAndATickedBoxIsANewChoice', async () => {
    for (const [posted, expected] of [[undefined, 0], [false, 0], [true, 1]] as const) {
      const h = new Harness();
      await pending(h);
      const { followUpToken } = await h.confirmLatest();
      await withdraw(h);
      assert.equal((await h.post('/api/v1/waitlist/follow-up', { followUpToken, formVersion: 'f1', useCase: 'exploring', designPartnerContact: posted })).status, 204);
      assert.equal(h.entry()!.design_partner_contact, expected, String(posted));
    }
  });

  test('givenWithdrawnChoice_whenUnsubscribed_thenTheUnsubscribeEventNamesTheRemainingPurposeOnly', async () => {
    for (const taken of [true, false]) {
      const h = new Harness();
      await confirmed(h);
      if (taken) await withdraw(h);
      await h.post('/api/v1/waitlist/unsubscribe', { manageToken: await h.link('manage') });
      assert.equal(events(h).at(-1), `unsubscribed ${taken ? 'waitlist' : BOTH} email_link`);
    }
  });

  test('givenUnsubscribedEntry_whenWithdrawn_thenStaysUnsubscribedWithItsRetention', async () => {
    const h = new Harness();
    await confirmed(h);
    await h.post('/api/v1/waitlist/unsubscribe', { manageToken: await h.link('manage') });
    const { purge_after: end } = h.entry()!;
    h.clock.advance(HOUR);
    assert.equal((await withdraw(h)).status, 200);
    assert.deepEqual([h.entry()!.status, h.entry()!.purge_after, h.entry()!.design_partner_contact], ['unsubscribed', end, 0]);
  });

  test('givenPendingRejoinWithTheChoice_whenWithdrawnByEitherAcceptedLink_thenTheRejoinStays', async () => {
    for (const epoch of [1, 2]) {
      const h = new Harness();
      await pending(h, false);
      await h.confirmLatest();
      await h.post('/api/v1/waitlist/unsubscribe', { manageToken: await h.link('manage') });
      h.clock.advance(HOUR);
      await pending(h);
      assert.equal((await withdraw(h, await h.link('manage', epoch))).status, 200);
      assert.deepEqual([h.entry()!.status, h.entry()!.manage_epoch], ['pending', 1]);
      await h.confirmLatest();
      assert.equal(h.entry()!.design_partner_contact, 0);
    }
  });
});

// ==================== REFUSALS ====================

describe('who can withdraw the choice', () => {
  test('givenOneClickForgedOrOldLink_whenWithdrawing_thenInvalidLinkAndTheChoiceStays', async () => {
    const h = new Harness();
    await confirmed(h);
    const state = entry(h);
    const manage = await h.link('manage');
    for (const token of [await h.link('unsubscribe'), await h.link('manage', 2), forgedLink(manage), 'm1.1.x', 'x'.repeat(201)]) {
      const response = await withdraw(h, token);
      assert.equal(response.status, 400);
      assert.equal((await bodyOf(response)).code, 'invalid-link');
    }
    assert.equal(entry(h), state);
    assert.equal(h.db.count('follow_up_answer'), 1);
  });

  test('givenErasedEntry_whenWithdrawing_thenAlreadyDeletedAndNothingWritten', async () => {
    const h = new Harness();
    await confirmed(h);
    const manage = await h.link('manage');
    await h.post('/api/v1/waitlist/erasure', { manageToken: manage });
    assert.deepEqual(await bodyOf(await withdraw(h, manage)), { status: 'already-deleted' });
    assert.equal(h.db.count('consent_event'), 0);
  });

  test('givenManyAttemptsFromOneAddress_whenTheStrictHourlyCapIsReached_thenRateLimited', async () => {
    const h = new Harness({ env: { BUDGET_IP_MANAGE_HOUR: '2' } });
    await confirmed(h);
    const answers: number[] = [];
    for (let index = 0; index < 3; index += 1) answers.push((await withdraw(h, 'm1.1.x')).status);
    assert.deepEqual(answers, [400, 400, 429]);
  });
});

// ==================== A RESTORE NEVER BRINGS IT BACK ====================

describe('the restore', () => {
  /** Runs `after` behind the restore point, rewinds to it and reconciles, `applies` times. */
  async function restoreAround(h: Harness, after: () => Promise<void>, applies = 1): Promise<RestoreCounts> {
    h.clock.advance(60_000);
    const point = h.clock.now;
    const copy = snapshot(h.db);
    h.clock.advance(60_000);
    await after();
    h.clock.advance(60_000);
    const exported = parseExport(JSON.parse(JSON.stringify(await exportForRestore(h.db, h.clock.now))));
    rewind(h.db, copy);
    let counts: RestoreCounts | undefined;
    for (let index = 0; index < applies; index += 1) {
      const result = await applyAfterRestore(h.db, await loadConfig(h.env), exported, point, h.clock.now);
      counts ??= result;
    }
    return counts!;
  }

  test('givenRestoreBeforeTheWithdrawal_whenReconciled_thenChoiceAndAnswersStayGoneAndTheEntryStaysConfirmed', async () => {
    const h = new Harness();
    await confirmed(h);
    const counts = await restoreAround(h, async () => { await withdraw(h); });
    assert.deepEqual([counts.choicesWithdrawn, counts.answersDeleted], [1, 1]);
    assert.deepEqual([h.entry()!.status, h.entry()!.design_partner_contact, h.db.count('follow_up_answer')], ['confirmed', 0, 0]);
    assert.equal(events(h).at(-1), 'follow_up_saved waitlist system');
  });

  test('givenNothingWithdrawn_whenReconciled_thenChoiceAndAnswersStayAndNoEventIsWritten', async () => {
    const h = new Harness();
    await confirmed(h);
    const recorded = events(h);
    const counts = await restoreAround(h, async () => undefined);
    assert.deepEqual([counts.choicesWithdrawn, counts.answersDeleted], [0, 0]);
    assert.deepEqual([h.entry()!.design_partner_contact, h.db.count('follow_up_answer')], [1, 1]);
    assert.deepEqual(events(h), recorded);
  });

  test('givenPendingEntryAtTheRestorePointWithdrawnLater_whenItsRestoredLinkConfirms_thenNoChoice', async () => {
    const h = new Harness();
    await pending(h);
    const token = await h.latestConfirmToken();
    await restoreAround(h, async () => {
      await h.confirmLatest();
      await withdraw(h);
    });
    assert.equal(h.entry()!.status, 'pending');
    assert.equal(events(h).at(-1), 'submitted waitlist system');
    assert.equal((await h.post('/api/v1/waitlist/confirmations', { token })).status, 200);
    assert.equal(h.entry()!.design_partner_contact, 0);
  });

  test('givenPendingEntryConfirmedAfterThePoint_whenReconciled_thenItsStandingChoiceIsKept', async () => {
    const h = new Harness();
    await pending(h);
    const token = await h.latestConfirmToken();
    await restoreAround(h, async () => { await h.confirmLatest(); });
    await h.post('/api/v1/waitlist/confirmations', { token });
    assert.equal(h.entry()!.design_partner_contact, 1);
  });

  test('givenReconciliationAppliedTwice_whenCompared_thenTheSecondChangesNothing', async () => {
    const once = new Harness();
    await confirmed(once);
    await restoreAround(once, async () => { await withdraw(once); });
    const twice = new Harness();
    await confirmed(twice);
    await restoreAround(twice, async () => { await withdraw(twice); }, 2);
    assert.deepEqual(events(twice), events(once));
    assert.equal(twice.entry()!.design_partner_contact, 0);
  });

  test('givenASecondRestoreToTheSamePoint_whenReconciledWithANewExport_thenTheFirstOnesResultHolds', async () => {
    const h = new Harness();
    await confirmed(h);
    h.clock.advance(60_000);
    const point = h.clock.now;
    const copy = snapshot(h.db);
    h.clock.advance(60_000);
    await withdraw(h);
    for (let round = 0; round < 2; round += 1) {
      h.clock.advance(60_000);
      const exported = await exportForRestore(h.db, h.clock.now);
      assert.deepEqual(exported.choices, [], `round ${round}`);
      rewind(h.db, copy);
      await applyAfterRestore(h.db, await loadConfig(h.env), exported, point, h.clock.now);
      assert.equal(h.entry()!.design_partner_contact, 0, `round ${round}`);
    }
  });

  test('givenRejoinWithoutTheChoiceAfterThePoint_whenReconciled_thenTheOldChoiceDoesNotReturn', async () => {
    const h = new Harness();
    await confirmed(h);
    await restoreAround(h, async () => {
      await h.post('/api/v1/waitlist/unsubscribe', { manageToken: await h.link('manage') });
      h.clock.advance(HOUR);
      await pending(h, false);
      await h.confirmLatest();
    });
    assert.deepEqual([h.entry()!.design_partner_contact, h.db.count('follow_up_answer')], [0, 0]);
  });

  test('givenExport_whenWritten_thenIdsAndYesOrNoOnlyAndEarlierOrMalformedOnesRefused', async () => {
    const h = new Harness();
    await confirmed(h);
    const exported = await exportForRestore(h.db, h.clock.now);
    assert.deepEqual(exported.choices, [{ id: String(h.entry()!.id), designPartner: true, answers: true }]);
    assert.ok(!JSON.stringify(exported).includes('exploring'));
    const read = (change: Record<string, unknown>) => () => parseExport(JSON.parse(JSON.stringify({ ...exported, ...change })));
    assert.doesNotThrow(read({}));
    assert.throws(read({ format: 'waitlist-restore-export/1' }), /not a restore export/);
    assert.throws(read({ choices: undefined }), /not a restore export/);
    assert.throws(read({ choices: [{ id: 'x', designPartner: true, answers: false }] }), /not a restore export/);
    assert.throws(read({ choices: [{ ...exported.choices[0], designPartner: 1 }] }), /not a restore export/);
  });
});
