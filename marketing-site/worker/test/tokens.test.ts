// Confirmation, follow-up, unsubscribe, one-click and erasure (plan 11.4, 11.8; ADR-042 decision 6
// and exception B; SEC-10, PRIV-3, PRIV-5): single-use tokens, constant-time link MACs, the epoch
// rules of re-joins and revocations, and races.
import assert from 'node:assert/strict';
import { describe, test } from 'node:test';
import { DAY, HOUR, loadConfig } from '../src/config.ts';
import { revokeLinks } from '../src/ops.ts';
import { Harness, ORIGIN, bodyOf } from './harness.ts';

const oneClickRequest = (h: Harness, token: string, body = 'List-Unsubscribe=One-Click', type = 'application/x-www-form-urlencoded') =>
  h.fetch(h.request(`/api/v1/waitlist/unsubscribe/${token}`, { body, headers: { 'Content-Type': type, 'CF-Connecting-IP': '198.51.100.20' } }));

async function pendingEntry(h: Harness, email = 'person@mail.example'): Promise<string> {
  assert.equal((await h.submit(email)).status, 202);
  return await h.latestConfirmToken();
}

async function confirmedEntry(h: Harness, email = 'person@mail.example'): Promise<Record<string, unknown>> {
  await pendingEntry(h, email);
  const body = await h.confirmLatest();
  assert.equal(body.httpStatus, 200);
  return body;
}

/** Unsubscribes and submits again: a pending re-join at the entry's unchanged epoch. */
async function pendingRejoin(h: Harness): Promise<{ oldManage: string; oldOneClick: string }> {
  await confirmedEntry(h);
  const oldManage = await h.link('manage');
  const oldOneClick = await h.link('unsubscribe');
  assert.equal((await h.post('/api/v1/waitlist/unsubscribe', { manageToken: oldManage })).status, 200);
  h.clock.advance(HOUR);
  assert.equal((await h.submit('person@mail.example')).status, 202);
  assert.equal(h.entry()!.status, 'pending');
  assert.notEqual(h.entry()!.unsubscribed_at, null);
  return { oldManage, oldOneClick };
}

describe('confirmation', () => {
  test('givenLiveToken_whenConfirming_thenConfirmedWithFollowUpToken', async () => {
    const h = new Harness();
    const token = await pendingEntry(h);
    const response = await h.post('/api/v1/waitlist/confirmations', { token });
    assert.equal(response.status, 200);
    const body = await bodyOf(response);
    assert.equal(body.status, 'confirmed');
    assert.match(String(body.followUpToken), /^[A-Za-z0-9_-]{43}$/);
    assert.equal(body.followUpExpiresAt, new Date(h.clock.now + HOUR).toISOString());
    assert.equal(h.entry()!.status, 'confirmed');
    assert.equal(h.db.count('confirmation_token', 'used_at IS NOT NULL'), 1);
  });

  test('givenUsedToken_whenConfirmingAgain_thenIdempotentWithoutFollowUpToken', async () => {
    const h = new Harness();
    const token = await pendingEntry(h);
    await h.post('/api/v1/waitlist/confirmations', { token });
    const before = JSON.stringify(h.db.rows('waitlist_entry'));
    const response = await h.post('/api/v1/waitlist/confirmations', { token });
    assert.equal(response.status, 200);
    assert.deepEqual(await bodyOf(response), { status: 'confirmed' });
    assert.equal(JSON.stringify(h.db.rows('waitlist_entry')), before);
    assert.equal(h.db.count('follow_up_token'), 1);
  });

  test('givenExpiredToken_whenConfirming_thenGone', async () => {
    const h = new Harness();
    const token = await pendingEntry(h);
    h.clock.advance(48 * HOUR);
    const response = await h.post('/api/v1/waitlist/confirmations', { token });
    assert.equal(response.status, 410);
    assert.equal((await bodyOf(response)).code, 'link-expired');
    assert.equal(h.entry()!.status, 'pending');
  });

  test('givenSupersededToken_whenConfirming_thenGone', async () => {
    const h = new Harness();
    const first = await pendingEntry(h);
    h.clock.advance(5 * 60_000);
    const second = await pendingEntry(h);
    assert.notEqual(first, second);
    assert.equal((await h.post('/api/v1/waitlist/confirmations', { token: first })).status, 410);
    assert.equal((await h.post('/api/v1/waitlist/confirmations', { token: second })).status, 200);
  });

  test('givenUnknownOrMalformedToken_whenConfirming_thenGoneOrInvalidLink', async () => {
    const h = new Harness();
    assert.equal((await h.post('/api/v1/waitlist/confirmations', { token: 'A'.repeat(43) })).status, 410);
    for (const token of ['short', 'A'.repeat(44), `${'A'.repeat(42)}=`, 'A'.repeat(42) + '+']) {
      const response = await h.post('/api/v1/waitlist/confirmations', { token });
      assert.equal(response.status, 400, token);
      assert.equal((await bodyOf(response)).code, 'invalid-link');
    }
  });

  test('givenConcurrentConfirmations_whenRacing_thenExactlyOneTransition', async () => {
    const h = new Harness();
    const token = await pendingEntry(h);
    const responses = await Promise.all([1, 2, 3, 4].map(() => h.post('/api/v1/waitlist/confirmations', { token })));
    const bodies = await Promise.all(responses.map((response) => bodyOf(response)));
    assert.deepEqual(responses.map((response) => response.status), [200, 200, 200, 200]);
    assert.equal(bodies.filter((body) => body.followUpToken !== undefined).length, 1);
    assert.equal(h.db.count('consent_event', "kind = 'confirmed'"), 1);
    assert.equal(h.db.count('follow_up_token'), 1);
  });

  test('givenGetOfConfirmPage_whenScannerPrefetches_thenEntryStaysPending', async () => {
    const h = new Harness();
    const token = await pendingEntry(h);
    for (const request of [h.request(`/api/v1/waitlist/confirmations?token=${token}`, { method: 'GET' }), h.request('/confirm/', { method: 'GET' })]) {
      await h.fetch(request);
    }
    assert.equal(h.entry()!.status, 'pending');
  });

  test('givenUnsubscribedPendingEntry_whenEarlierConfirmationTokenPosted_thenExpiredLink', async () => {
    const h = new Harness();
    const token = await pendingEntry(h);
    assert.equal((await h.post('/api/v1/waitlist/unsubscribe', { manageToken: await h.link('manage') })).status, 200);
    const response = await h.post('/api/v1/waitlist/confirmations', { token });
    assert.equal(response.status, 410);
    assert.equal(h.entry()!.status, 'unsubscribed');
  });

  test('givenConfirmedEntries_whenAudited_thenEachHasSubmittedSentAndConfirmedEvents', async () => {
    const h = new Harness();
    await confirmedEntry(h);
    const kinds = h.db.rows('consent_event').map((event) => event.kind);
    assert.ok(kinds.includes('submitted'));
    assert.ok(kinds.includes('confirmed'));
    for (const event of h.db.rows('consent_event')) {
      assert.equal(event.notice_version, 'n1-placeholder');
      assert.equal((event.notice_sha256 as Uint8Array).length, 32);
      assert.equal(event.form_version, 'f2');
    }
  });
});

describe('follow-up', () => {
  test('givenFollowUpToken_whenAnswersPosted_thenSavedOnceAndRetentionRestarted', async () => {
    const h = new Harness();
    const { followUpToken } = await confirmedEntry(h);
    h.clock.advance(10 * 60_000);
    const body = { followUpToken, formVersion: 'f1', useCase: 'replace_in_house', monthlyVolume: '100k_1m', receiverRegion: 'north_america', designPartnerContact: true };
    assert.equal((await h.post('/api/v1/waitlist/follow-up', body)).status, 204);
    const answer = h.db.rows('follow_up_answer')[0]!;
    assert.equal(answer.use_case, 'replace_in_house');
    assert.equal(answer.receiver_region, 'north_america');
    assert.equal(h.entry()!.design_partner_contact, 1);
    assert.equal(h.db.count('consent_event', "kind = 'follow_up_saved' AND purposes = 'waitlist+design_partner'"), 1);
    assert.equal((await h.post('/api/v1/waitlist/follow-up', body)).status, 410, 'single use');
  });

  // The confirmation page's box always starts empty, so an unticked box says nothing about an earlier
  // choice: false and an absent field both keep it, and the consent event records what still holds.
  for (const [earlier, posted, kept] of [[true, false, true], [true, undefined, true], [true, true, true], [false, false, false], [false, undefined, false], [false, true, true]] as const) {
    test(`givenDesignPartnerChoice_${earlier}_whenAnswersPostedWith_${posted}_thenChoiceAndConsentAre_${kept}`, async () => {
      const h = new Harness();
      await h.submit('partner@mail.example', { extra: { designPartnerContact: earlier } });
      const { followUpToken } = await h.confirmLatest();
      h.clock.advance(60_000);
      const response = await h.post('/api/v1/waitlist/follow-up', { followUpToken, formVersion: 'f1', useCase: 'exploring', designPartnerContact: posted });
      assert.equal(response.status, 204);
      assert.equal(h.entry()!.design_partner_contact, kept ? 1 : 0);
      const purposes = (value: boolean) => (value ? 'waitlist+design_partner' : 'waitlist');
      assert.deepEqual(h.db.rows('consent_event').map((event) => [event.kind, event.purposes]), [
        ['submitted', purposes(earlier)], ['confirmation_sent', purposes(earlier)], ['confirmed', purposes(earlier)], ['follow_up_saved', purposes(kept)],
      ]);
    });
  }

  test('givenUnconfirmedEntry_whenFollowUpPosted_thenRejectedAndNothingStored', async () => {
    const h = new Harness();
    await pendingEntry(h);
    const response = await h.post('/api/v1/waitlist/follow-up', { followUpToken: `${'B'.repeat(42)}A`, formVersion: 'f1', useCase: 'exploring' });
    assert.equal(response.status, 410);
    assert.equal(h.db.count('follow_up_answer'), 0);
  });

  test('givenUnenumeratedOrFreeTextAnswer_whenPosted_thenBadRequestAndNothingStored', async () => {
    const h = new Harness();
    const { followUpToken } = await confirmedEntry(h);
    for (const extra of [{ useCase: 'something else' }, { monthlyVolume: 1000 }, { receiverRegion: 'eu' }, { notes: 'free text' }, { designPartnerContact: 'yes' }]) {
      const response = await h.post('/api/v1/waitlist/follow-up', { followUpToken, formVersion: 'f1', ...extra });
      assert.equal(response.status, 400, JSON.stringify(extra));
    }
    assert.equal(h.db.count('follow_up_answer'), 0);
  });

  test('givenExpiredFollowUpToken_whenPosted_thenGone', async () => {
    const h = new Harness();
    const { followUpToken } = await confirmedEntry(h);
    h.clock.advance(HOUR);
    assert.equal((await h.post('/api/v1/waitlist/follow-up', { followUpToken, formVersion: 'f1', useCase: 'exploring' })).status, 410);
  });
});

describe('unsubscribe and erasure', () => {
  test('givenManageToken_whenUnsubscribing_thenUnsubscribedLedgerRowAndQueuedMailCancelled', async () => {
    const h = new Harness({ hold: true });
    await pendingEntry(h);
    const response = await h.post('/api/v1/waitlist/unsubscribe', { manageToken: await h.link('manage') });
    assert.equal(response.status, 200);
    assert.deepEqual(await bodyOf(response), { status: 'unsubscribed' });
    assert.equal(h.entry()!.status, 'unsubscribed');
    assert.equal(h.db.count('withdrawal_ledger', "kind = 'unsubscribed'"), 1);
    assert.equal(h.db.count('email_outbox', "status = 'cancelled' AND params_ciphertext IS NULL"), 1);
    assert.equal(h.db.count('confirmation_token', 'superseded_at IS NOT NULL'), 1);
    assert.equal(Number(h.entry()!.purge_after) <= h.clock.now + 30 * DAY, true);
  });

  test('givenRepeatedUnsubscribe_whenProcessed_thenOnlyLedgerRowExpiryExtended', async () => {
    const h = new Harness();
    await confirmedEntry(h);
    const manageToken = await h.link('manage');
    await h.post('/api/v1/waitlist/unsubscribe', { manageToken });
    const entry = JSON.stringify(h.entry());
    const row = h.db.rows('withdrawal_ledger')[0]!;
    const events = h.db.count('consent_event');
    h.clock.advance(3 * DAY);
    assert.equal((await h.post('/api/v1/waitlist/unsubscribe', { manageToken })).status, 200);
    const after = h.db.rows('withdrawal_ledger')[0]!;
    assert.equal(after.recorded_at, row.recorded_at, 'the row keeps the start of the UNSUBSCRIBED period');
    assert.equal(Number(after.expires_at), Number(row.expires_at) + 3 * DAY);
    const { last_request: _a, ...entryNow } = h.entry()!;
    const { last_request: _b, ...entryBefore } = JSON.parse(entry) as Record<string, unknown>;
    assert.deepEqual(JSON.parse(JSON.stringify(entryNow)), entryBefore, 'purge_after and the rest of the entry are unchanged');
    assert.equal(h.db.count('consent_event'), events);
  });

  test('givenOneClickPost_whenListUnsubscribeBody_thenUnsubscribedWithoutOriginHeader', async () => {
    const h = new Harness();
    await confirmedEntry(h);
    const response = await oneClickRequest(h, await h.link('unsubscribe'));
    assert.equal(response.status, 200);
    assert.equal(h.entry()!.status, 'unsubscribed');
    assert.equal(h.db.count('consent_event', "kind = 'unsubscribed' AND channel = 'one_click_header'"), 1);
  });

  test('givenOneClickMultipartBody_whenPosted_thenUnsubscribed', async () => {
    const h = new Harness();
    await confirmedEntry(h);
    const form = new FormData();
    form.set('List-Unsubscribe', 'One-Click');
    const encoded = new Response(form);
    const response = await oneClickRequest(h, await h.link('unsubscribe'), await encoded.text(), encoded.headers.get('Content-Type')!);
    assert.equal(response.status, 200);
    assert.equal(h.entry()!.status, 'unsubscribed');
  });

  test('givenOneClickWithOtherBodyOrGet_whenPosted_thenNothingChanges', async () => {
    const h = new Harness();
    await confirmedEntry(h);
    const token = await h.link('unsubscribe');
    for (const body of ['', 'List-Unsubscribe=One-Click&x=1', 'List-Unsubscribe=Yes', 'list-unsubscribe=one-click']) {
      assert.equal((await oneClickRequest(h, token, body)).status, 400, body);
    }
    assert.equal((await h.fetch(h.request(`/api/v1/waitlist/unsubscribe/${token}`, { method: 'GET' }))).status, 405);
    assert.equal((await oneClickRequest(h, token, 'List-Unsubscribe=One-Click', 'application/json')).status, 415);
    assert.equal(h.entry()!.status, 'confirmed');
  });

  test('givenOneClickToken_whenErasing_thenInvalidLink', async () => {
    const h = new Harness();
    await confirmedEntry(h);
    const response = await h.post('/api/v1/waitlist/erasure', { manageToken: await h.link('unsubscribe') });
    assert.equal(response.status, 400);
    assert.equal((await bodyOf(response)).code, 'invalid-link');
    assert.equal(h.db.count('waitlist_entry'), 1);
  });

  test('givenManageTokenOnOneClickRoute_whenPosted_thenInvalidLink', async () => {
    const h = new Harness();
    await confirmedEntry(h);
    assert.equal((await oneClickRequest(h, await h.link('manage'))).status, 400);
    assert.equal(h.entry()!.status, 'confirmed');
  });

  test('givenTamperedOrForeignLink_whenUsed_thenInvalidLink', async () => {
    const h = new Harness();
    await confirmedEntry(h);
    const token = await h.link('manage');
    const parts = token.split('.');
    const tampered = [
      [...parts.slice(0, 4), `${parts[4]!.slice(0, -1)}${parts[4]!.endsWith('A') ? 'B' : 'A'}`].join('.'),
      [parts[0], '2', ...parts.slice(2)].join('.'),
      [parts[0], parts[1], crypto.randomUUID(), parts[3], parts[4]].join('.'),
      [...parts.slice(0, 3), '2', parts[4]].join('.'),
      'm1.1.not-a-uuid.1.x',
    ];
    for (const manageToken of tampered) assert.equal((await h.post('/api/v1/waitlist/unsubscribe', { manageToken })).status, 400);
    const other = new Harness();
    await confirmedEntry(other);
    const foreign = await other.link('manage');
    assert.equal((await h.post('/api/v1/waitlist/unsubscribe', { manageToken: foreign.replace(String(other.entry()!.id), String(h.entry()!.id)) })).status, 400);
    assert.equal(h.entry()!.status, 'confirmed');
  });

  test('givenRetiredKeyVersion_whenLinkUsed_thenInvalidLink', async () => {
    const h = new Harness();
    await confirmedEntry(h);
    const token = await h.link('manage');
    const ring = JSON.parse(String(h.env.MANAGE_LINK_KEYS)) as Record<string, string>;
    const next = new Harness({ env: { ...h.env, MANAGE_LINK_KEYS: JSON.stringify({ 'dev-2': ring['dev-1'] }), MANAGE_LINK_KEY_ID: 'dev-2' } });
    (next.env as Record<string, unknown>).DB = h.db;
    assert.equal((await next.post('/api/v1/waitlist/unsubscribe', { manageToken: token })).status, 400);
  });

  test('givenManageToken_whenErasing_thenEntryAndChildrenGoneAndErasedLedgerRow', async () => {
    const h = new Harness();
    const { followUpToken } = await confirmedEntry(h);
    await h.post('/api/v1/waitlist/follow-up', { followUpToken, formVersion: 'f1', useCase: 'exploring' });
    const manageToken = await h.link('manage');
    const response = await h.post('/api/v1/waitlist/erasure', { manageToken });
    assert.equal(response.status, 200);
    assert.deepEqual(await bodyOf(response), { status: 'erased' });
    for (const table of ['waitlist_entry', 'consent_event', 'confirmation_token', 'follow_up_token', 'follow_up_answer', 'email_outbox']) assert.equal(h.db.count(table), 0, table);
    assert.equal(h.db.count('rate_counter', "scope = 'email_send_day'"), 0);
    assert.deepEqual(h.db.rows('withdrawal_ledger').map((row) => row.kind), ['erased']);
    assert.equal((await h.post('/api/v1/waitlist/erasure', { manageToken })).status, 200, 'also for an entry already erased');
  });

  test('givenUnsubscribeDuringLeaseState_whenProcessed_thenLeasedRowCancelledAndFenceBroken', async () => {
    const h = new Harness({ hold: true });
    await pendingEntry(h);
    h.db.sqlite.exec("UPDATE email_outbox SET status = 'sending', lease_until = 1, lease_token = X'00112233445566778899aabbccddeeff'");
    await h.post('/api/v1/waitlist/unsubscribe', { manageToken: await h.link('manage') });
    const row = h.db.rows('email_outbox')[0]!;
    assert.equal(row.status, 'cancelled');
    assert.equal(row.lease_token, null);
  });

  test('givenManageRoutesHammered_whenStrictHourlyCapReached_thenRateLimited', async () => {
    const h = new Harness({ env: { BUDGET_IP_MANAGE_HOUR: '3' }, limits: { RL_MANAGE: 100 } });
    for (let index = 0; index < 3; index += 1) assert.equal((await h.post('/api/v1/waitlist/unsubscribe', { manageToken: 'm1.1.x' })).status, 400);
    assert.equal((await h.post('/api/v1/waitlist/unsubscribe', { manageToken: 'm1.1.x' })).status, 429);
  });
});

describe('link epochs (ADR-042 decision 6)', () => {
  test('givenManageLinkWithOldEpoch_whenUnsubscribing_thenInvalidLink', async () => {
    const h = new Harness();
    await confirmedEntry(h);
    const old = await h.link('manage');
    await revokeLinks(h.db, await loadConfig(h.env), String(h.entry()!.id), h.clock.now);
    const response = await h.post('/api/v1/waitlist/unsubscribe', { manageToken: old });
    assert.equal(response.status, 400);
    assert.equal((await bodyOf(response)).code, 'invalid-link');
    assert.equal(h.entry()!.status, 'confirmed');
  });

  test('givenMaintainerRevocation_whenOldOneClickTokenPosted_thenInvalidLink', async () => {
    const h = new Harness();
    await confirmedEntry(h);
    const old = await h.link('unsubscribe');
    await revokeLinks(h.db, await loadConfig(h.env), String(h.entry()!.id), h.clock.now);
    assert.equal(Number(h.entry()!.manage_epoch), 2);
    assert.equal((await oneClickRequest(h, old)).status, 400);
    assert.equal((await oneClickRequest(h, await h.link('unsubscribe'))).status, 200);
  });

  test('givenRejoinedAfterUnsubscribe_whenOldOneClickTokenPosted_thenInvalidLinkAndEntryStaysConfirmed', async () => {
    const h = new Harness();
    const { oldOneClick } = await pendingRejoin(h);
    assert.equal((await h.confirmLatest()).httpStatus, 200);
    assert.equal(Number(h.entry()!.manage_epoch), 2);
    assert.equal((await oneClickRequest(h, oldOneClick)).status, 400);
    assert.equal(h.entry()!.status, 'confirmed');
  });

  test('givenRejoinedAfterUnsubscribe_whenOldManageTokenErases_thenInvalidLinkAndEntryKept', async () => {
    const h = new Harness();
    const { oldManage } = await pendingRejoin(h);
    await h.confirmLatest();
    assert.equal((await h.post('/api/v1/waitlist/erasure', { manageToken: oldManage })).status, 400);
    assert.equal(h.db.count('waitlist_entry'), 1);
  });

  test('givenRejoinConfirmed_whenOneClickTokenFromItsConfirmationMailPosted_thenUnsubscribed', async () => {
    const h = new Harness();
    await pendingRejoin(h);
    // The re-join's confirmation mail carries links at manage_epoch + 1.
    const fromMail = await h.link('unsubscribe', Number(h.entry()!.manage_epoch) + 1);
    await h.confirmLatest();
    assert.equal((await oneClickRequest(h, fromMail)).status, 200);
    assert.equal(h.entry()!.status, 'unsubscribed');
  });

  test('givenPendingRejoin_whenNextEpochOneClickTokenPosted_thenRejoinCancelled', async () => {
    const h = new Harness({ hold: true });
    await pendingRejoin(h);
    const token = await h.latestConfirmToken();
    const next = await h.link('unsubscribe', Number(h.entry()!.manage_epoch) + 1);
    assert.equal((await oneClickRequest(h, next)).status, 200);
    const entry = h.entry()!;
    assert.equal(entry.status, 'unsubscribed');
    assert.equal(Number(entry.manage_epoch), 2);
    assert.equal(h.db.count('email_outbox', "status = 'pending'"), 0, 'the confirmation mail is cancelled');
    assert.equal((await h.post('/api/v1/waitlist/confirmations', { token })).status, 410, 'the confirmation token is superseded');
    assert.equal(h.db.count('withdrawal_ledger', "kind = 'unsubscribed' AND recorded_at = ?", h.clock.now), 1, 'the ledger row is written afresh');
  });

  test('givenPendingRejoin_whenOldEpochOneClickTokenPosted_thenRejoinCancelledOnce', async () => {
    const h = new Harness();
    const { oldOneClick } = await pendingRejoin(h);
    assert.equal((await oneClickRequest(h, oldOneClick)).status, 200);
    assert.equal(h.entry()!.status, 'unsubscribed');
    assert.equal(Number(h.entry()!.manage_epoch), 2);
  });

  test('givenCancelledRejoin_whenOldEpochOneClickTokenPosted_thenInvalidLink', async () => {
    const h = new Harness();
    const { oldOneClick } = await pendingRejoin(h);
    assert.equal((await oneClickRequest(h, oldOneClick)).status, 200);
    // The cancelled re-join's own mail links (epoch 2) keep answering; the leaked epoch-1 path is retired.
    assert.equal((await oneClickRequest(h, oldOneClick)).status, 400);
    assert.equal((await oneClickRequest(h, await h.link('unsubscribe', 2))).status, 200);
  });

  test('givenRejoinConfirmed_whenLedgerRead_thenNoUnsubscribedRowForAddress', async () => {
    const h = new Harness();
    await pendingRejoin(h);
    assert.equal(h.db.count('withdrawal_ledger', "kind = 'unsubscribed'"), 1, 'held while the re-join is pending');
    await h.confirmLatest();
    assert.equal(h.db.count('withdrawal_ledger', "kind = 'unsubscribed'"), 0);
  });

  for (const offset of [0, 1]) {
    test(`givenPendingRejoinRevoked_whenEitherEarlierEpochTokenPosted_thenInvalidLink (epoch + ${offset})`, async () => {
      const h = new Harness();
      await pendingRejoin(h);
      const token = await h.latestConfirmToken();
      const earlier = await h.link('unsubscribe', 1 + offset);
      await revokeLinks(h.db, await loadConfig(h.env), String(h.entry()!.id), h.clock.now);
      assert.equal(Number(h.entry()!.manage_epoch), 3, 'moved past both epochs the links carried');
      assert.equal((await oneClickRequest(h, earlier)).status, 400);
      assert.equal(h.entry()!.status, 'pending');
      assert.equal((await h.post('/api/v1/waitlist/confirmations', { token })).status, 200, 'the confirmation token still confirms');
    });
  }

  test('givenEpochOutsideAcceptedPair_whenPosted_thenInvalidLink', async () => {
    const h = new Harness();
    await confirmedEntry(h);
    assert.equal((await h.post('/api/v1/waitlist/unsubscribe', { manageToken: await h.link('manage', 2) })).status, 400, 'epoch + 1 only for a pending re-join');
    assert.equal((await h.post('/api/v1/waitlist/unsubscribe', { manageToken: await h.link('manage', 1) })).status, 200);
  });

  test('givenOriginHeaderOnManageRoute_whenMissing_thenForbiddenButOneClickExempt', async () => {
    const h = new Harness();
    await confirmedEntry(h);
    const missing = await h.fetch(h.request('/api/v1/waitlist/unsubscribe', { body: JSON.stringify({ manageToken: await h.link('manage') }), headers: { 'Content-Type': 'application/json' } }));
    assert.equal(missing.status, 403);
    const foreign = await h.fetch(h.request(`/api/v1/waitlist/unsubscribe/${await h.link('unsubscribe')}`, {
      body: 'List-Unsubscribe=One-Click', headers: { 'Content-Type': 'application/x-www-form-urlencoded', Origin: 'https://mail.example' },
    }));
    assert.equal(foreign.status, 200);
    assert.equal(ORIGIN.startsWith('http://'), true);
  });
});
