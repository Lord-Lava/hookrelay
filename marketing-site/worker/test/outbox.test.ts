// The fenced outbox, the pre-send re-check, the send budget and the capture transport (ADR-042
// decision 9, plan 11.5 steps 7 to 9 and 11.8; PRIV-6, SEC-18; MW.4 criterion 5).
import assert from 'node:assert/strict';
import { describe, test } from 'node:test';
import { DAY, HOUR, loadConfig, ConfigError, checkVars } from '../src/config.ts';
import { TEMPLATES } from '../src/legal.generated.ts';
import { render, type MailTransport, type OutgoingMail, type SendResult } from '../src/mail.ts';
import { backoff, dispatchDue, dispatchRow } from '../src/outbox.ts';
import { queueBetaUpdate, revokeLinks, updateRecipients } from '../src/ops.ts';
import { Harness, bodyOf } from './harness.ts';

const IDENTITY = { name: 'Sender & Co', postalAddress: '1 Test Street, 560001 Testville', replyTo: null };

/** A transport that records every call and answers from a script (default: accepted). */
function scripted(...answers: (SendResult | 'hang')[]): MailTransport & { calls: OutgoingMail[] } {
  const calls: OutgoingMail[] = [];
  return {
    name: 'scripted',
    calls,
    async send(mail, signal) {
      calls.push(mail);
      const answer = answers.shift() ?? { ok: true, messageId: `msg-${calls.length}` };
      if (answer === 'hang') return new Promise<SendResult>((resolve) => signal.addEventListener('abort', () => resolve({ ok: false, code: 'timeout' })));
      return answer;
    },
  };
}

async function dispatch(h: Harness, transport?: MailTransport, extra: { sendTimeoutMs?: number } = {}): Promise<Record<string, number>> {
  const config = await loadConfig(h.env);
  return dispatchDue({ db: h.db, config, transport: transport ?? (await import('../src/mail.ts')).captureTransport(h.db, config, () => h.clock.now), now: () => h.clock.now, random: () => 0.5, ...extra });
}

describe('dispatch and rendering', () => {
  test('givenNewSubmission_whenDispatchedAfterResponse_thenOneCapturedMailWithHeadersAndLinks', async () => {
    const h = new Harness();
    await h.submit('mail@mail.example');
    const mails = await h.captured();
    assert.equal(mails.length, 1);
    const mail = mails[0]!;
    assert.equal(mail.to, 'mail@mail.example');
    assert.equal(mail.kind, 'confirm');
    assert.match(String(mail.confirmToken), /^[A-Za-z0-9_-]{43}$/);
    assert.match(String(mail.manageToken), /^m1\.1\.[0-9a-f-]{36}\.1\./);
    assert.match(String(mail.oneClickToken), /^u1\.1\.[0-9a-f-]{36}\.1\./);
    assert.equal(h.db.rows('email_outbox')[0]!.status, 'sent');
    assert.equal(h.db.rows('email_outbox')[0]!.params_ciphertext, null, 'parameters wiped at the terminal state');
    assert.equal(h.db.count('consent_event', "kind = 'confirmation_sent' AND template_version = 'confirm-t1-placeholder' AND provider_message_id IS NOT NULL"), 1);
  });

  test('givenSentConfirmation_whenHeadersInspected_thenListUnsubscribeAndPostPresent', async () => {
    const h = new Harness();
    await h.submit('headers@mail.example');
    const mail = (await h.captured())[0]!;
    assert.match(mail.headers['List-Unsubscribe']!, /^<http:\/\/127\.0\.0\.1:8787\/api\/v1\/waitlist\/unsubscribe\/u1\.[^>]+>$/);
    assert.equal(mail.headers['List-Unsubscribe-Post'], 'List-Unsubscribe=One-Click');
    assert.ok(mail.text.includes('/manage/#token=m1.'));
    assert.ok(mail.html.includes('/manage/#token=m1.'));
  });

  test('givenTemplate_whenRendered_thenNoRemoteResourceOrTrackingLink', () => {
    for (const version of Object.keys(TEMPLATES)) {
      const mail = render(version, { confirmUrl: 'https://site.example/confirm/#token=x', manageUrl: 'https://site.example/manage/#token=y', oneClickUrl: 'https://site.example/u' }, IDENTITY);
      assert.doesNotMatch(mail.html, /<(?:img|script|link|iframe|style)\b|\ssrc=|url\(/i, version);
      const links = [...mail.html.matchAll(/href="([^"]+)"/g)].map((match) => match[1]);
      assert.ok(links.every((link) => link === 'https://site.example/confirm/#token=x' || link === 'https://site.example/manage/#token=y'), version);
      assert.ok(!/[?&](?:utm_|ref=|track)/i.test(mail.text + mail.html), version);
    }
  });

  test('givenHtmlSpecialCharactersInLinks_whenRendered_thenEscapedInHtmlPart', () => {
    const mail = render('confirm-t1-placeholder', { confirmUrl: 'https://s.example/c/#token="><b>', manageUrl: 'https://s.example/m', oneClickUrl: 'https://s.example/u' }, IDENTITY);
    assert.ok(!mail.html.includes('"><b>'));
    assert.ok(mail.html.includes('&quot;&gt;&lt;b&gt;'));
  });
});

describe('failures and retries', () => {
  test('givenProviderUnavailable_whenDispatching_thenOutboxRetriesWithBackoffUntilGiveUp', async () => {
    const h = new Harness({ hold: true });
    await h.submit('retry@mail.example');
    const transport = scripted(...new Array<SendResult>(40).fill({ ok: false, code: 'provider_unavailable' }));
    const delays: number[] = [];
    for (let round = 0; round < 40; round += 1) {
      await dispatch(h, transport);
      const row = h.db.rows('email_outbox')[0]!;
      if (row.status !== 'pending') break;
      delays.push(Number(row.next_attempt_at) - h.clock.now);
      h.clock.now = Number(row.next_attempt_at);
    }
    assert.deepEqual(delays.slice(0, 5), [30_000, 120_000, 600_000, 1_800_000, 3_600_000], 'the published backoff (jitter at its midpoint)');
    const row = h.db.rows('email_outbox')[0]!;
    assert.equal(row.status, 'failed');
    assert.equal(row.params_ciphertext, null);
    assert.ok(h.clock.now - Number(row.created_at) < 23 * HOUR + HOUR);
    assert.equal(h.db.count('consent_event', "kind = 'confirmation_sent'"), 0);
  });

  test('givenJitter_whenBackoffComputed_thenWithinFiftyPercent', () => {
    for (let attempt = 1; attempt <= 8; attempt += 1) {
      const base = [30_000, 120_000, 600_000, 1_800_000, 3_600_000][Math.min(attempt, 5) - 1]!;
      assert.equal(backoff(attempt, () => 0), base * 0.5);
      assert.equal(backoff(attempt, () => 0.999999), Math.round(base * 1.499999));
    }
  });

  test('givenPermanentRejection_whenDispatching_thenFailedAndParamsWiped', async () => {
    const h = new Harness({ hold: true });
    await h.submit('reject@mail.example');
    await dispatch(h, scripted({ ok: false, code: 'rejected_permanent' }));
    const row = h.db.rows('email_outbox')[0]!;
    assert.equal(row.status, 'failed');
    assert.equal(row.last_error_code, 'rejected_permanent');
    assert.equal(row.params_ciphertext, null);
  });

  test('givenProviderTimeout_whenDispatching_thenRetriedAsTimeout', async () => {
    const h = new Harness({ hold: true });
    await h.submit('slow@mail.example');
    await dispatch(h, scripted('hang'), { sendTimeoutMs: 5 });
    const row = h.db.rows('email_outbox')[0]!;
    assert.equal(row.status, 'pending');
    assert.equal(row.last_error_code, 'timeout');
  });

  test('givenExpiredLeaseHolder_whenRecordingOutcome_thenNoRowChangedAndNoSecondConsentEvent', async () => {
    const h = new Harness({ hold: true });
    await h.submit('lease@mail.example');
    const config = await loadConfig(h.env);
    const id = String(h.db.rows('email_outbox')[0]!.id);
    let release: (value: SendResult) => void = () => undefined;
    const slow: MailTransport = { name: 'slow', send: () => new Promise<SendResult>((resolve) => { release = resolve; }) };
    const first = dispatchRow({ db: h.db, config, transport: slow, now: () => h.clock.now, sendTimeoutMs: 10_000 }, id);
    await new Promise((resolve) => setTimeout(resolve, 5));
    // The first dispatcher's lease runs out while its call hangs; a second dispatcher takes over.
    h.clock.advance(61_000);
    assert.equal(await dispatchRow({ db: h.db, config, transport: scripted(), now: () => h.clock.now }, id), 'sent');
    release({ ok: true, messageId: 'late' });
    assert.equal(await first, 'sent');
    const row = h.db.rows('email_outbox')[0]!;
    assert.equal(row.provider_message_id, 'msg-1', 'the late outcome changed nothing');
    assert.equal(h.db.count('consent_event', "kind = 'confirmation_sent'"), 1);
  });

  test('givenCrashAfterProviderAccept_whenRedispatched_thenSameProviderIdempotencyKey', async () => {
    const h = new Harness({ hold: true });
    await h.submit('crash@mail.example');
    const transport = scripted();
    // A crash after the provider's acceptance: neither the outcome nor the fallback is recorded.
    h.db.failStatement = /SET status = '(?:sent|pending)'/;
    assert.equal((await dispatch(h, transport)).error, 1);
    h.db.failStatement = null;
    assert.equal(h.db.rows('email_outbox')[0]!.status, 'sending');
    h.clock.advance(61_000);
    await dispatch(h, transport);
    assert.equal(transport.calls.length, 2);
    assert.equal(transport.calls[0]!.idempotencyKey, transport.calls[1]!.idempotencyKey);
    assert.equal(transport.calls[0]!.text, transport.calls[1]!.text, 'the same token and links (MW.8 plan correction 1)');
    assert.equal(h.db.rows('email_outbox')[0]!.status, 'sent');
  });

  test('givenCaptureTransport_whenSameIdempotencyKeySentTwice_thenOneCapturedMail', async () => {
    const h = new Harness({ hold: true });
    await h.submit('dup@mail.example');
    h.db.failStatement = /SET status = '(?:sent|pending)'/;
    assert.equal((await dispatch(h)).error, 1);
    h.db.failStatement = null;
    h.clock.advance(61_000);
    await dispatch(h);
    assert.equal((await h.captured()).length, 1);
  });

  test('givenRevocationBetweenAttempts_whenRetried_thenIdempotencyKeyIncludesRenderedEpoch', async () => {
    const h = new Harness({ hold: true });
    await h.submit('revoke@mail.example');
    const transport = scripted({ ok: false, code: 'provider_unavailable' });
    await dispatch(h, transport);
    await revokeLinks(h.db, await loadConfig(h.env), String(h.entry()!.id), h.clock.now);
    h.clock.now = Number(h.db.rows('email_outbox')[0]!.next_attempt_at);
    await dispatch(h, transport);
    const [first, second] = transport.calls;
    assert.match(first!.idempotencyKey, /\.1$/);
    assert.match(second!.idempotencyKey, /\.2$/);
    assert.equal(first!.idempotencyKey.split('.')[0], second!.idempotencyKey.split('.')[0]);
    assert.ok(second!.text.includes('.2.'), 'links at the new epoch');
  });
});

describe('pre-send re-check', () => {
  // The withdrawal lands after the lease and before the pre-send re-check, as a concurrent request.
  const RECHECK = /FROM email_outbox o JOIN waitlist_entry e/;

  test('givenErasureDuringLease_whenDispatcherRechecks_thenMailCancelled', async () => {
    const h = new Harness({ hold: true });
    await h.submit('erase@mail.example');
    const manageToken = await h.link('manage');
    const id = String(h.db.rows('email_outbox')[0]!.id);
    h.db.beforeFirst = { pattern: RECHECK, run: async () => {
      assert.equal(h.db.rows('email_outbox')[0]!.status, 'sending', 'the dispatcher holds the lease');
      assert.equal((await h.post('/api/v1/waitlist/erasure', { manageToken })).status, 200);
    } };
    const transport = scripted();
    assert.equal(await dispatchRow({ db: h.db, config: await loadConfig(h.env), transport, now: () => h.clock.now }, id), 'cancelled');
    assert.equal(h.db.beforeFirst, null, 'the erasure ran during the lease');
    assert.equal(transport.calls.length, 0);
    assert.equal(h.db.count('email_outbox'), 0);
  });

  test('givenUnsubscribeDuringLease_whenDispatcherRechecks_thenMailCancelled', async () => {
    const h = new Harness({ hold: true });
    await h.submit('unsub@mail.example');
    await h.cron();
    await h.confirmLatest();
    await queueBetaUpdate(h.db, 'beta-update-t1-placeholder', h.clock.now);
    const manageToken = await h.link('manage');
    const id = String(h.db.rows('email_outbox').find((row) => row.kind === 'beta_update')!.id);
    h.db.beforeFirst = { pattern: RECHECK, run: async () => {
      assert.equal((await h.post('/api/v1/waitlist/unsubscribe', { manageToken })).status, 200);
    } };
    const transport = scripted();
    assert.equal(await dispatchRow({ db: h.db, config: await loadConfig(h.env), transport, now: () => h.clock.now }, id), 'cancelled');
    assert.equal(h.db.beforeFirst, null, 'the unsubscribe ran during the lease');
    assert.equal(transport.calls.length, 0, 'no mail after the unsubscribe');
    assert.equal(h.db.rows('email_outbox').find((row) => row.id === id)!.status, 'cancelled');
  });

  test('givenUnsubscribedEntryWithQueuedMail_whenDispatcherRechecks_thenCancelledAsWithdrawn', async () => {
    const h = new Harness({ hold: true });
    await h.submit('recheck@mail.example');
    // The ledger and the entry say UNSUBSCRIBED while the row is still pending (a row the cancel missed).
    h.db.sqlite.exec("UPDATE waitlist_entry SET status = 'unsubscribed', unsubscribed_at = updated_at");
    const transport = scripted();
    await dispatch(h, transport);
    assert.equal(transport.calls.length, 0);
    assert.equal(h.db.rows('email_outbox')[0]!.last_error_code, 'withdrawn');
  });

  test('givenPendingRejoin_whenConfirmMailDispatched_thenSentDespiteUnsubscribedLedgerRow', async () => {
    const h = new Harness();
    await h.submit('rejoin@mail.example');
    await h.confirmLatest();
    await h.post('/api/v1/waitlist/unsubscribe', { manageToken: await h.link('manage') });
    h.clock.advance(HOUR);
    await h.submit('rejoin@mail.example');
    assert.equal(h.db.count('withdrawal_ledger', "kind = 'unsubscribed'"), 1);
    const mails = await h.captured();
    assert.equal(mails.length, 2);
    assert.match(String(mails[1]!.manageToken), /^m1\.1\.[0-9a-f-]{36}\.2\./, 'links at manage_epoch + 1');
  });

  test('givenCancelledRejoin_whenItsConfirmMailDispatched_thenCancelled', async () => {
    const h = new Harness({ hold: true });
    await h.submit('cancel@mail.example');
    await h.cron();
    await h.confirmLatest();
    await h.post('/api/v1/waitlist/unsubscribe', { manageToken: await h.link('manage') });
    h.clock.advance(HOUR);
    await h.submit('cancel@mail.example');
    // The re-join is cancelled before its mail goes out; force the row back to pending as if the
    // cancel had raced the queue, so the dispatcher's own re-check is what stops it.
    await h.fetch(h.request(`/api/v1/waitlist/unsubscribe/${await h.link('unsubscribe', 2)}`, { body: 'List-Unsubscribe=One-Click', headers: { 'Content-Type': 'application/x-www-form-urlencoded' } }));
    h.db.sqlite.exec("UPDATE email_outbox SET status = 'pending', completed_at = NULL, last_error_code = NULL WHERE kind = 'confirm' AND status = 'cancelled' AND params_ciphertext IS NULL");
    const transport = scripted();
    await dispatch(h, transport);
    assert.equal(transport.calls.length, 0);
  });

  test('givenUnsubscribedLedgerRow_whenBetaUpdateDispatched_thenCancelled', async () => {
    const h = new Harness({ hold: true });
    await h.submit('beta@mail.example');
    await h.cron();
    await h.confirmLatest();
    await queueBetaUpdate(h.db, 'beta-update-t1-placeholder', h.clock.now);
    // A ledger row written after the entry was created applies to it (decision 10).
    h.db.sqlite.prepare("INSERT INTO withdrawal_ledger SELECT email_hash, email_hash_version, 'unsubscribed', ?, ? FROM waitlist_entry").run(h.clock.now + 1, h.clock.now + DAY);
    const transport = scripted();
    await dispatch(h, transport);
    assert.equal(transport.calls.length, 0);
    assert.equal(h.db.count('email_outbox', "kind = 'beta_update' AND status = 'cancelled' AND last_error_code = 'withdrawn'"), 1);
  });

  test('givenConfirmedEntry_whenBetaUpdateQueued_thenSentWithManageLinkAndNoConfirmLink', async () => {
    const h = new Harness({ hold: true });
    await h.submit('update@mail.example');
    await h.cron();
    await h.confirmLatest();
    assert.equal(await queueBetaUpdate(h.db, 'beta-update-t1-placeholder', h.clock.now), 1);
    await h.cron();
    const mail = (await h.captured()).at(-1)!;
    assert.equal(mail.kind, 'beta_update');
    assert.equal(mail.confirmToken, null);
    assert.match(String(mail.manageToken), /^m1\./);
    assert.match(String(mail.oneClickToken), /^u1\./);
  });

  test('givenPersonWithTheUpdate_whenQueuedAgain_thenOnlyThoseWithoutIt', async () => {
    const h = new Harness();
    const add = async (email: string) => {
      await h.submit(email, { ip: '198.51.100.9' });
      await h.post('/api/v1/waitlist/confirmations', { token: (await h.captured()).filter((mail) => mail.kind === 'confirm').at(-1)!.confirmToken });
    };
    await add('first@mail.example');
    assert.equal(await queueBetaUpdate(h.db, 'beta-update-t1-placeholder', h.clock.now), 1);
    await h.cron();
    await add('second@mail.example');
    const at = h.clock.now;
    assert.deepEqual(await updateRecipients(h.db, 'beta-update-t1-placeholder'), { missing: 1, queued: 1, firstQueuedAt: at });
    assert.equal(await queueBetaUpdate(h.db, 'beta-update-t1-placeholder', at), 1);
    assert.equal(await queueBetaUpdate(h.db, 'beta-update-t1-placeholder', at), 0);
    // Another version is another mailing.
    assert.equal(await queueBetaUpdate(h.db, 'beta-update-t2', at), 2);
  });

  test('givenRevokedPendingRejoin_whenConfirmMailDispatched_thenSentWithLinksAtNewEpoch', async () => {
    const h = new Harness({ hold: true });
    await h.submit('revoked@mail.example');
    await h.cron();
    await h.confirmLatest();
    await h.post('/api/v1/waitlist/unsubscribe', { manageToken: await h.link('manage') });
    h.clock.advance(HOUR);
    await h.submit('revoked@mail.example');
    await revokeLinks(h.db, await loadConfig(h.env), String(h.entry()!.id), h.clock.now);
    assert.equal(Number(h.entry()!.manage_epoch), 3);
    const transport = scripted();
    await dispatch(h, transport);
    assert.equal(transport.calls.length, 1);
    assert.match(transport.calls[0]!.idempotencyKey, /\.4$/, 'a pending re-join renders manage_epoch + 1');
  });

  test('givenErasedAddressResubmitted_whenConfirmMailDispatched_thenSent', async () => {
    const h = new Harness();
    await h.submit('erased@mail.example');
    await h.post('/api/v1/waitlist/erasure', { manageToken: await h.link('manage') });
    h.clock.advance(HOUR);
    await h.submit('erased@mail.example');
    // The erasure deleted the first mail's captured copy; the new entry's mail is sent.
    assert.equal((await h.captured()).length, 1);
    assert.equal(h.db.rows('email_outbox')[0]!.status, 'sent');
    assert.equal(h.db.count('withdrawal_ledger', "kind = 'erased'"), 1);
  });

  test('givenUnsubscribedEntryPurgedWhileLedgerRowHeld_whenResubmitted_thenConfirmMailSent', async () => {
    const h = new Harness();
    await h.submit('purged@mail.example');
    await h.post('/api/v1/waitlist/unsubscribe', { manageToken: await h.link('manage') });
    h.db.sqlite.exec('DELETE FROM waitlist_entry');
    h.clock.advance(HOUR);
    await h.submit('purged@mail.example');
    assert.equal(h.db.count('withdrawal_ledger', "kind = 'unsubscribed'"), 1);
    assert.equal((await h.captured()).length, 2, 'the ledger row predates the new entry, so it does not apply');
  });

  test('givenPersonWhoLeftAndJoinedAgain_whenTheSameTemplateIsQueued_thenANewRecipient', async () => {
    const h = new Harness();
    const template = 'beta-update-t1-placeholder';
    await h.submit('again@mail.example');
    await h.confirmLatest();
    assert.equal(await queueBetaUpdate(h.db, template, h.clock.now), 1);
    assert.equal(await queueBetaUpdate(h.db, template, h.clock.now), 0, 'one mail for one entry');
    await h.post('/api/v1/waitlist/unsubscribe', { manageToken: await h.link('manage') });
    h.clock.advance(2 * DAY);
    await h.cron('17 3 * * *');
    assert.equal(h.db.count('email_outbox'), 0, 'the record went with the entry');
    await h.submit('again@mail.example');
    await h.confirmLatest();
    assert.equal(await queueBetaUpdate(h.db, template, h.clock.now), 1);
  });

  test('givenSuppressedAddressResubmitted_whenDispatching_thenNoMail', async () => {
    const h = new Harness({ hold: true });
    await h.submit('suppressed@mail.example');
    h.db.sqlite.exec("INSERT INTO withdrawal_ledger SELECT email_hash, email_hash_version, 'suppressed', 1, 9999999999999 FROM waitlist_entry");
    const transport = scripted();
    await dispatch(h, transport);
    assert.equal(transport.calls.length, 0);
    assert.equal(h.db.rows('email_outbox')[0]!.last_error_code, 'suppressed');
  });

  test('givenSupersededTokenMail_whenDispatched_thenCancelled', async () => {
    const h = new Harness({ hold: true });
    await h.submit('newest@mail.example');
    h.clock.advance(5 * 60_000);
    await h.submit('newest@mail.example');
    const transport = scripted();
    await dispatch(h, transport);
    assert.equal(transport.calls.length, 1, 'only the mail with the live token is sent');
  });
});

describe('PRIV-4 at least once', () => {
  const events = (h: Harness) => h.db.rows('consent_event').map((row) => String(row.kind));

  test('givenDeliveredButTimedOutConfirmMail_whenConfirmedBeforeRetry_thenConfirmationSentEventRecorded', async () => {
    const h = new Harness({ hold: true });
    await h.submit('timed-out@mail.example');
    const token = await h.latestConfirmToken();
    // The provider delivers but its answer never comes: the attempt times out and the row waits.
    assert.equal((await dispatch(h, scripted('hang'), { sendTimeoutMs: 5 })).retry, 1);
    assert.equal((await h.post('/api/v1/waitlist/confirmations', { token })).status, 200, 'the reader confirms from the delivered mail');
    h.clock.advance(HOUR);
    const transport = scripted();
    assert.equal((await dispatch(h, transport)).cancelled, 1);
    assert.equal(transport.calls.length, 0, 'nothing is sent again');
    assert.deepEqual(events(h), ['submitted', 'confirmed', 'confirmation_sent']);
    const sent = h.db.rows('consent_event').find((row) => row.kind === 'confirmation_sent')!;
    assert.equal(sent.provider_message_id, null);
    assert.equal(sent.template_version, 'confirm-t1-placeholder');
  });

  test('givenTwoSubmissions_whenSecondMailTimedOutAndUsed_thenOneSentEventPerSubmission', async () => {
    const h = new Harness({ hold: true });
    await h.submit('twice@mail.example');
    await dispatch(h, scripted());
    h.clock.advance(5 * 60_000);
    await h.submit('twice@mail.example');
    const token = await h.latestConfirmToken();
    assert.equal((await dispatch(h, scripted('hang'), { sendTimeoutMs: 5 })).retry, 1);
    await h.post('/api/v1/waitlist/confirmations', { token });
    h.clock.advance(HOUR);
    await dispatch(h, scripted());
    assert.equal(events(h).filter((kind) => kind === 'submitted').length, 2);
    assert.equal(events(h).filter((kind) => kind === 'confirmation_sent').length, 2, 'one per submission whose mail went out');
    h.clock.advance(HOUR);
    await dispatch(h, scripted());
    assert.equal(events(h).filter((kind) => kind === 'confirmation_sent').length, 2, 'never a second one for the same submission');
  });

  test('givenUnattemptedConfirmMail_whenEntryAlreadyConfirmed_thenCancelledWithoutEvent', async () => {
    const h = new Harness({ hold: true });
    await h.submit('never-tried@mail.example');
    await h.confirmLatest();
    await dispatch(h, scripted());
    assert.deepEqual(events(h), ['submitted', 'confirmed']);
  });
});

describe('a row that cannot be sent (security review: no poison row)', () => {
  const sendCount = (h: Harness) => Number(h.db.sqlite.prepare("SELECT coalesce(sum(count), 0) AS n FROM rate_counter WHERE scope = 'global_send_hour'").get()!.n);
  const corruptions: [string, string][] = [
    ['an address that does not decrypt', 'UPDATE waitlist_entry SET email_ciphertext = randomblob(40) WHERE id = (SELECT entry_id FROM email_outbox ORDER BY created_at LIMIT 1)'],
    ['parameters that do not decrypt', 'UPDATE email_outbox SET params_ciphertext = randomblob(40) WHERE id = (SELECT id FROM email_outbox ORDER BY created_at LIMIT 1)'],
    ['an unknown template version', "UPDATE email_outbox SET template_version = 'unknown-t9' WHERE id = (SELECT id FROM email_outbox ORDER BY created_at LIMIT 1)"],
  ];
  for (const [name, corrupt] of corruptions) {
    test(`givenUnsendableRow_whenCronRuns_thenItFailsOnceWithoutBudgetAndTheRowsBehindItAreSent (${name})`, async () => {
      const h = new Harness({ hold: true, env: { BUDGET_IP_SUBMIT_HOUR: '50' } });
      await h.submit('poison@mail.example');
      h.clock.advance(1000);
      await h.submit('behind@mail.example');
      h.db.sqlite.exec(corrupt);
      const transport = scripted();
      const counts = await dispatch(h, transport);
      assert.equal(counts.failed, 1);
      assert.equal(counts.sent, 1);
      assert.equal(transport.calls.length, 1, 'the row behind the unsendable one is sent');
      const failed = h.db.rows('email_outbox').find((row) => row.status === 'failed')!;
      assert.equal(failed.last_error_code, 'internal_error');
      assert.equal(failed.params_ciphertext, null, 'its parameters are wiped at the terminal state');
      assert.equal(sendCount(h), 1, 'the unsendable row spent none of the send budget');
      h.clock.advance(HOUR);
      assert.deepEqual(await dispatch(h, transport), { given_up: 0 }, 'nothing is due any more');
    });
  }

  test('givenTransientDatabaseError_whenDispatching_thenRowBackOffAndOtherRowsCarryOn', async () => {
    const h = new Harness({ hold: true, env: { BUDGET_IP_SUBMIT_HOUR: '50' } });
    await h.submit('transient@mail.example');
    const first = String(h.db.rows('email_outbox')[0]!.id);
    h.clock.advance(1000);
    await h.submit('carries-on@mail.example');
    // Only the first row's re-check fails, as a transient error would.
    h.db.failOnce = /^SELECT 1 AS live FROM confirmation_token/;
    const transport = scripted();
    const counts = await dispatch(h, transport);
    assert.equal(counts.retry, 1);
    assert.equal(counts.sent, 1);
    const row = h.db.rows('email_outbox').find((entry) => entry.id === first)!;
    assert.equal(row.status, 'pending');
    assert.equal(row.last_error_code, 'internal_error');
    assert.ok(Number(row.next_attempt_at) > h.clock.now, 'it waits for its backoff');
    h.clock.advance(HOUR);
    assert.equal((await dispatch(h, transport)).sent, 1, 'and is sent once the error has passed');
  });

  test('givenFailingCronPass_whenScheduled_thenOneErrorLogLineAndNoThrow', async () => {
    const h = new Harness({ hold: true });
    await h.submit('cron-error@mail.example');
    h.db.failStatement = /^UPDATE email_outbox SET status = 'failed', completed_at = :now|^UPDATE email_outbox SET status = 'failed'/;
    h.logs.length = 0;
    await h.cron();
    h.db.failStatement = null;
    const lines = h.logs.map((line) => JSON.parse(line) as Record<string, unknown>);
    assert.equal(lines.length, 1);
    assert.equal(lines[0]!.outcome, 'error');
  });
});

describe('send budget', () => {
  test('givenGlobalSendBudgetReached_whenSubmitting_thenStoredAndMailDeferred', async () => {
    const h = new Harness({ env: { BUDGET_SEND_24_HOURS: '1', BUDGET_IP_SUBMIT_HOUR: '50' } });
    const first = await h.submit('b1@mail.example');
    assert.deepEqual(await bodyOf(first), { status: 'check-your-inbox', mailDelayed: false });
    const response = await h.submit('b2@mail.example');
    assert.equal(response.status, 202);
    assert.equal(h.db.count('waitlist_entry'), 2);
    const deferred = h.db.rows('email_outbox').find((row) => row.status === 'pending')!;
    assert.equal(deferred.last_error_code, 'budget_exhausted');
    assert.equal((await h.captured()).length, 1);
    // The flag reads the complete hours only: in the next hour the 202 says mail is delayed.
    h.clock.advance(HOUR);
    const later = await h.submit('b3@mail.example');
    assert.deepEqual(await bodyOf(later), { status: 'check-your-inbox', mailDelayed: true }, 'the breaker is open');
  });

  test('givenBudgetOneMailShort_whenVictimAddressProbed_thenNextAnswerTellsNothingAboutIt', async () => {
    // Security review: with the flag read from the current hour, an attacker who brings the budget one
    // mail short could tell from its next answer whether the probed address got a mail (new or
    // unsubscribed) or not (confirmed, suppressed, in its cooldown).
    const answers: Record<string, unknown>[] = [];
    for (const victim of ['new', 'confirmed'] as const) {
      const h = new Harness({ env: { BUDGET_SEND_24_HOURS: '1', BUDGET_IP_SUBMIT_HOUR: '50' } });
      if (victim === 'confirmed') {
        await h.submit('victim@mail.example');
        await h.confirmLatest();
        h.clock.advance(HOUR);
      }
      h.db.sqlite.exec("DELETE FROM rate_counter WHERE scope LIKE 'global_send_%'");
      await h.submit('victim@mail.example');
      answers.push(await bodyOf(await h.submit('attacker@mail.example')));
    }
    assert.deepEqual(answers[0], answers[1]);
  });

  test('givenSendBudgetExhausted_whenDispatching_thenDeferredUntilWindowFreesAndConfirmFirst', async () => {
    const h = new Harness({ hold: true, env: { BUDGET_SEND_24_HOURS: '4', BUDGET_IP_SUBMIT_HOUR: '50' } });
    await h.submit('c0@mail.example');
    await h.cron();
    await h.confirmLatest();
    await queueBetaUpdate(h.db, 'beta-update-t1-placeholder', h.clock.now);
    for (let index = 1; index <= 4; index += 1) await h.submit(`c${index}@mail.example`);
    const transport = scripted();
    await dispatch(h, transport);
    // The budget is 4: 1 already sent, then 3 confirmations; the update (75 % share: 3) waits.
    assert.deepEqual(transport.calls.map((call) => call.kind), ['confirm', 'confirm', 'confirm']);
    assert.equal(h.db.count('email_outbox', "status = 'pending' AND last_error_code = 'budget_exhausted'"), 2);
    // The deferred rows wait for the next hour; when the rolling window
    // frees a share, the confirmation goes first.
    const waiting = h.db.rows('email_outbox').filter((row) => row.status === 'pending');
    assert.ok(waiting.every((row) => Number(row.next_attempt_at) >= h.clock.now - (h.clock.now % HOUR) + HOUR));
    h.db.sqlite.exec("UPDATE rate_counter SET count = count - 1 WHERE scope = 'global_send_hour'");
    h.clock.advance(HOUR + 2 * 60_000);
    await dispatch(h, transport);
    assert.deepEqual(transport.calls.map((call) => call.kind), ['confirm', 'confirm', 'confirm', 'confirm']);
    assert.equal(h.db.count('email_outbox', "kind = 'beta_update' AND status = 'pending'"), 1);
    // An update that has waited for its 14 days without a call fails.
    h.clock.advance(14 * DAY);
    await dispatch(h, transport);
    assert.equal(h.db.count('email_outbox', "kind = 'beta_update' AND status = 'failed'"), 1);
  });

  test('givenMonthlyCapReached_whenDispatching_thenNoSendBeyondCap', async () => {
    const h = new Harness({ hold: true, env: { BUDGET_SEND_24_HOURS: '1000', BUDGET_SEND_31_DAYS: '3', BUDGET_IP_SUBMIT_HOUR: '50' } });
    const transport = scripted();
    for (let day = 0; day < 5; day += 1) {
      await h.submit(`m${day}@mail.example`, { ip: `203.0.113.${day + 1}` });
      await dispatch(h, transport);
      h.clock.advance(DAY);
    }
    assert.equal(transport.calls.length, 3);
    // After 31 days the first sends leave the window.
    h.clock.advance(31 * DAY);
    await h.submit('later@mail.example');
    await dispatch(h, transport);
    assert.equal(transport.calls.length, 4);
  });
});

describe('cron, logs and the capture transport', () => {
  test('givenMaintenanceMode_whenCronRuns_thenNothingDispatched', async () => {
    const h = new Harness({ hold: true });
    await h.submit('maint@mail.example');
    const maintained = new Harness({ env: { ...h.env, MAINTENANCE_MODE: 'on' } });
    await maintained.worker.scheduled({ cron: '* * * * *', scheduledTime: h.clock.now }, { ...h.env, MAINTENANCE_MODE: 'on' }, maintained.ctx());
    assert.equal(h.db.rows('email_outbox')[0]!.status, 'pending');
    assert.match(maintained.logs.at(-1)!, /"outcome":"skipped"/);
  });

  test('givenCapturedMail_whenFlowRuns_thenNoLogLineContainsToken', async () => {
    const h = new Harness();
    await h.submit('tokens@mail.example');
    const mail = (await h.captured())[0]!;
    await h.post('/api/v1/waitlist/confirmations', { token: mail.confirmToken });
    await h.cron();
    for (const secret of [mail.confirmToken!, mail.manageToken!, mail.oneClickToken!, 'tokens@mail.example']) {
      assert.ok(h.logs.every((line) => !line.includes(secret)), 'no log line holds a token or the address');
    }
  });

  test('givenCaptureTransport_whenOriginIsProduction_thenWorkerRefusesToServe', async () => {
    const { siteOrigin } = await import('../../src/config/site.ts');
    for (const env of [{ ENVIRONMENT: 'production', SITE_ORIGIN: siteOrigin, CHALLENGE_VERIFIER: 'turnstile', TURNSTILE_SECRET: 'placeholder-not-a-secret' }, { ENVIRONMENT: 'preview', SITE_ORIGIN: siteOrigin }, { ENVIRONMENT: 'local', SITE_ORIGIN: siteOrigin }]) {
      const h = new Harness({ env });
      const response = await h.fetch(h.request('/api/v1/health', { method: 'GET' }));
      assert.equal(response.status, 503, env.ENVIRONMENT);
      // On production the preview-only capture ring and dev- key versions are refused first (MW.5
      // requirement 3); checkVars below proves the capture refusal on its own.
      assert.match(h.logs.at(-1)!, /"code":"config:(?:capture_transport_on_production|production_origin_outside_production|email_hash_key_id_not_production|capture_keys_on_production)"/);
      await h.worker.scheduled({ cron: '* * * * *', scheduledTime: 0 }, h.env, h.ctx());
      assert.match(h.logs.at(-1)!, /"outcome":"unavailable"/);
    }
    assert.throws(() => checkVars({ ENVIRONMENT: 'production', SITE_ORIGIN: siteOrigin, MAIL_TRANSPORT: 'capture', CHALLENGE_VERIFIER: 'turnstile' } as never),
      (error: unknown) => error instanceof ConfigError && error.code === 'capture_transport_on_production');
  });

  test('givenPreviewConfig_whenChecked_thenNoRealMailBinding', () => {
    // MW.4 has no real transport at all: any other transport name is refused.
    assert.throws(() => checkVars({ ENVIRONMENT: 'preview', SITE_ORIGIN: 'https://p.example', MAIL_TRANSPORT: 'cloudflare', CHALLENGE_VERIFIER: 'turnstile' } as never),
      (error: unknown) => error instanceof ConfigError && error.code === 'unknown_mail_transport');
  });
});
