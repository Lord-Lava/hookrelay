// POST /api/v1/waitlist (plan 11.2, 11.5, 11.8; ADR-042 decisions 6 to 8; SEC-9, PRIV-5): the
// constant answer, the idempotency claim, the challenge, the caps and the one atomic batch.
import assert from 'node:assert/strict';
import { describe, test } from 'node:test';
import { stubVerifier, type ChallengeVerifier } from '../src/challenge.ts';
import { DAY, HOUR, loadConfig } from '../src/config.ts';
import { CURRENT_FORM } from '../src/legal.generated.ts';
import { mintLink } from '../src/tokens.ts';
import { Harness, bodyOf } from './harness.ts';

async function snapshot(response: Response): Promise<string> {
  const headers = [...response.headers.entries()].map(([name, value]) => `${name}: ${value}`).sort().join('\n');
  return `${response.status}\n${headers}\n\n${await response.text()}`;
}

async function confirmEntry(h: Harness): Promise<void> {
  assert.equal((await h.confirmLatest()).httpStatus, 200);
}

describe('enumeration resistance', () => {
  test('givenNewPendingConfirmedUnsubscribed_whenSubmitting_thenByteIdenticalResponses', async () => {
    const h = new Harness();
    const answers: string[] = [];
    // New.
    answers.push(await snapshot(await h.submit('state@mail.example')));
    // Pending (within the cooldown, and after it).
    answers.push(await snapshot(await h.submit('state@mail.example')));
    h.clock.advance(10 * 60_000);
    answers.push(await snapshot(await h.submit('state@mail.example')));
    // Confirmed.
    await confirmEntry(h);
    answers.push(await snapshot(await h.submit('state@mail.example')));
    // Unsubscribed.
    assert.equal((await h.post('/api/v1/waitlist/unsubscribe', { manageToken: await h.link('manage') })).status, 200);
    answers.push(await snapshot(await h.submit('state@mail.example')));
    assert.equal(new Set(answers).size, 1, 'every state answers the same bytes');
    assert.match(answers[0]!, /^202\n/);
    assert.match(answers[0]!, /\{"status":"check-your-inbox","mailDelayed":false\}$/);
  });

  test('givenHoneypotFilled_whenSubmitting_thenAcceptedButNothingStored', async () => {
    const h = new Harness();
    const response = await h.submit('bot@mail.example', { extra: { company: 'Acme' } });
    assert.equal(response.status, 202);
    assert.deepEqual(await bodyOf(response), { status: 'check-your-inbox', mailDelayed: false });
    for (const table of ['waitlist_entry', 'idempotency_record', 'email_outbox', 'rate_counter']) assert.equal(h.db.count(table), 0, table);
  });
});

describe('validation', () => {
  test('givenUnknownNoticeVersion_whenSubmitting_thenBadRequest', async () => {
    const h = new Harness();
    const response = await h.submit('notice@mail.example', { extra: { noticeVersion: 'n9-unknown' } });
    assert.equal(response.status, 400);
    assert.equal((await bodyOf(response)).code, 'unknown-notice-version');
  });

  test('givenEarlierNotice_whenSubmitting_thenBadRequest', async () => {
    const h = new Harness();
    const response = await h.submit('notice@mail.example', { extra: { noticeVersion: 'n0-placeholder' } });
    assert.equal((await bodyOf(response)).code, 'unknown-notice-version', 'its text says less than the current one');
    assert.equal(h.db.count('waitlist_entry'), 0);
  });

  test('givenUnknownOrEarlierFormVersion_whenSubmitting_thenBadRequest', async () => {
    const h = new Harness();
    // f1 had no box for the age and the country.
    for (const formVersion of ['f9', 'f1']) {
      const response = await h.submit('form@mail.example', { extra: { formVersion } });
      assert.equal(response.status, 400);
      assert.equal((await bodyOf(response)).code, 'invalid-request');
    }
  });

  test('givenAgeAndCountryNotConfirmed_whenSubmitting_thenBadRequestAndNothingStored', async () => {
    const h = new Harness();
    for (const [value, code] of [[false, 'age-and-country-not-confirmed'], [undefined, 'invalid-request'], [null, 'invalid-request'], ['true', 'invalid-request']] as const) {
      const response = await h.submit('box@mail.example', { extra: { ageAndCountryConfirmed: value } });
      assert.equal(response.status, 400);
      assert.equal((await bodyOf(response)).code, code, String(value));
    }
    for (const table of ['waitlist_entry', 'idempotency_record', 'email_outbox', 'rate_counter', 'consent_event', 'funnel_daily']) assert.equal(h.db.count(table), 0, table);
  });

  test('givenAgeAndCountryConfirmed_whenStored_thenTheFormVersionOfTheConsentEventStandsForIt', async () => {
    const h = new Harness();
    await h.submit('box@mail.example');
    assert.equal(h.db.rows('consent_event')[0]!.form_version, CURRENT_FORM);
  });

  test('givenMalformedAddresses_whenSubmitting_thenInvalidEmail', async () => {
    const h = new Harness();
    let ip = 0;
    for (const email of ['no-at.example', 'a@b@mail.example', '"quoted"@mail.example', 'a b@mail.example', 'a@example', 'a@exämple.com', 'é@mail.example',
      `${'a'.repeat(65)}@mail.example`, 'a@-example.com', 'a..b@mail.example', '.a@mail.example', 'a@example.c0m', '']) {
      ip += 1;
      const response = await h.submit(email, { ip: `192.0.2.${ip}` });
      assert.equal(response.status, 400, email);
      assert.ok(['invalid-email', 'invalid-request'].includes(String((await bodyOf(response)).code)), email);
    }
    assert.equal(h.db.count('waitlist_entry'), 0);
  });

  test('givenAddressOutsideTestDomains_whenSubmittingLocally_thenInvalidEmail', async () => {
    const h = new Harness();
    const response = await h.submit('person@example.com');
    assert.equal(response.status, 400);
    assert.equal((await bodyOf(response)).code, 'invalid-email');
    assert.equal(h.db.count('waitlist_entry'), 0);
  });

  test('givenPreviewOrigin_whenNonTestDomainSubmitted_thenRejected', async () => {
    const h = new Harness({ verifier: stubVerifier(), env: { ENVIRONMENT: 'preview', SITE_ORIGIN: 'https://marketing-preview.example.workers.dev', CHALLENGE_VERIFIER: 'turnstile', TURNSTILE_SECRET: 'placeholder-not-a-secret',
      EMAIL_HASH_KEY_ID: 'prev-1', EMAIL_ENC_KEY_ID: 'prev-1', MANAGE_LINK_KEY_ID: 'prev-1', CAPTURE_KEY_ID: 'prev-1' } });
    // Re-key the rings with the preview prefix.
    for (const name of ['EMAIL_HASH_KEYS', 'EMAIL_ENC_KEYS', 'MANAGE_LINK_KEYS', 'CAPTURE_KEYS']) {
      const ring = JSON.parse(String(h.env[name])) as Record<string, string>;
      h.env[name] = JSON.stringify({ 'prev-1': ring['dev-1'] });
    }
    const origin = 'https://marketing-preview.example.workers.dev';
    const refused = await h.post('/api/v1/waitlist', h.submission('someone@example.net'), { Origin: origin, 'Idempotency-Key': crypto.randomUUID() });
    assert.equal(refused.status, 400);
    assert.equal((await bodyOf(refused)).code, 'invalid-email');
    // Decision row 370 (MW.5): the preview accepts example.com addresses only, no reserved TLD.
    for (const email of ['tester@demo.example', 'tester@demo.test', 'tester@demo.invalid']) {
      assert.equal((await h.post('/api/v1/waitlist', h.submission(email), { Origin: origin, 'Idempotency-Key': crypto.randomUUID() })).status, 400, email);
    }
    assert.equal((await h.post('/api/v1/waitlist', h.submission('tester@example.com'), { Origin: origin, 'Idempotency-Key': crypto.randomUUID() })).status, 202);
  });

  test('givenAddressSpellings_whenSubmitted_thenNormalisedToOneEntry', async () => {
    const h = new Harness();
    await h.submit('  Mixed.Case@Mail.EXAMPLE ');
    await h.submit('mixed.case@mail.example');
    assert.equal(h.db.count('waitlist_entry'), 1);
  });

  test('givenMissingOrMalformedIdempotencyKey_whenSubmitting_thenBadRequest', async () => {
    const h = new Harness();
    for (const key of [undefined, 'not-a-uuid', '']) {
      const headers: Record<string, string> = key === undefined ? {} : { 'Idempotency-Key': key };
      const response = await h.post('/api/v1/waitlist', h.submission('key@mail.example'), headers);
      assert.equal(response.status, 400);
    }
  });
});

describe('idempotency', () => {
  test('givenSameIdempotencyKey_whenSubmittedTwice_thenOneEntryAndOneMail', async () => {
    const h = new Harness();
    const key = crypto.randomUUID();
    const body = h.submission('twice@mail.example');
    const first = await h.post('/api/v1/waitlist', body, { 'Idempotency-Key': key });
    const second = await h.post('/api/v1/waitlist', { ...body, challengeToken: 'stub-pass-second' }, { 'Idempotency-Key': key });
    assert.equal(first.status, 202);
    assert.equal(await snapshot(second), await snapshot(await h.post('/api/v1/waitlist', body, { 'Idempotency-Key': key })));
    assert.equal(h.db.count('waitlist_entry'), 1);
    assert.equal(h.db.count('email_outbox'), 1);
  });

  test('givenIdempotencyKeyWithDifferentBody_whenSubmitting_thenConflict', async () => {
    const h = new Harness();
    const key = crypto.randomUUID();
    assert.equal((await h.submit('first@mail.example', { key })).status, 202);
    const response = await h.submit('second@mail.example', { key });
    assert.equal(response.status, 409);
    assert.equal((await bodyOf(response)).code, 'idempotency-key-reused');
    assert.equal(h.db.count('waitlist_entry'), 1);
  });

  test('givenFieldEditedAfterResponse_whenResubmitted_thenNewKeyAndNoConflict', async () => {
    const h = new Harness();
    assert.equal((await h.submit('typo@exmaple.test')).status, 202);
    assert.equal((await h.submit('typo@example.test')).status, 202);
    assert.equal(h.db.count('waitlist_entry'), 2);
  });

  test('givenConcurrentSameKeyRequests_whenRacing_thenOneEntryOneMailAndLoserGetsStored202Or409', async () => {
    const h = new Harness();
    const key = crypto.randomUUID();
    const same = h.submission('race@mail.example');
    const responses = await Promise.all([
      h.post('/api/v1/waitlist', same, { 'Idempotency-Key': key }),
      h.post('/api/v1/waitlist', { ...same, challengeToken: 'stub-pass-other' }, { 'Idempotency-Key': key }),
      h.post('/api/v1/waitlist', h.submission('race-other@mail.example'), { 'Idempotency-Key': key }),
    ]);
    // Any of the three can claim the key first: each request awaits WebCrypto before its batch, and those
    // promises settle in no fixed order. The key then answers 202 to the claimant's body and 409 to any
    // other body, never 503. The first two send the same submission, so they always agree.
    const statuses = responses.map((response) => response.status).join(' ');
    assert.ok(['202 202 409', '409 409 202'].includes(statuses), statuses);
    assert.equal(h.db.count('idempotency_record'), 1);
    assert.equal(h.db.count('email_outbox'), 1);
    assert.equal(h.db.count('waitlist_entry'), 1);
  });

  test('givenEveryBranch_whenSubmitting_thenOneBatchAndAllOrNothing', async () => {
    const h = new Harness({ env: { BUDGET_IP_SUBMIT_HOUR: '100', BUDGET_PREFIX_MAIL_DAY: '100' } });
    const tables = ['waitlist_entry', 'idempotency_record', 'rate_counter', 'email_outbox', 'consent_event', 'confirmation_token', 'funnel_daily', 'withdrawal_ledger'];
    const state = () => tables.map((table) => JSON.stringify(h.db.rows(table)));
    const submissionBatches = () => h.db.batches.filter((batch) => batch[0]!.startsWith('DELETE FROM idempotency_record')).length;
    const branches: [string, string, () => Promise<void>][] = [
      ['new', 'branch@mail.example', async () => undefined],
      ['pending in cooldown', 'branch@mail.example', async () => undefined],
      ['pending after cooldown', 'branch@mail.example', async () => { h.clock.advance(5 * 60_000); }],
      ['pending after cooldown, third mail of the day', 'branch@mail.example', async () => { h.clock.advance(5 * 60_000); }],
      ['address mail cap reached', 'branch@mail.example', async () => {
        h.clock.advance(5 * 60_000);
        assert.equal(h.db.count('email_outbox', "entry_id = (SELECT id FROM waitlist_entry ORDER BY created_at LIMIT 1)"), 3);
      }],
      ['confirmed', 'branch-confirmed@mail.example', async () => {
        await h.submit('branch-confirmed@mail.example');
        await h.post('/api/v1/waitlist/confirmations', { token: await h.latestConfirmToken() });
      }],
      ['unsubscribed: a re-join', 'branch-confirmed@mail.example', async () => {
        const entry = h.db.rows('waitlist_entry').find((row) => row.status === 'confirmed')!;
        const manageToken = await mintLink(await loadConfig(h.env), 'manage', String(entry.id), Number(entry.manage_epoch));
        assert.equal((await h.post('/api/v1/waitlist/unsubscribe', { manageToken })).status, 200);
      }],
      ['suppressed', 'branch-suppressed@mail.example', async () => {
        await h.submit('branch-suppressed@mail.example');
        h.db.sqlite.exec("UPDATE waitlist_entry SET suppressed = 1 WHERE id = (SELECT id FROM waitlist_entry ORDER BY created_at DESC LIMIT 1)");
        h.clock.advance(5 * 60_000);
      }],
    ];
    for (const [name, email, setup] of branches) {
      h.clock.advance(61_000); // a fresh rate-limit window for each branch
      await setup();
      // All or nothing: a failure of the batch's last write leaves no row of the request behind.
      const before = state();
      h.db.failStatement = /INSERT INTO funnel_daily/;
      assert.equal((await h.submit(email)).status, 503, `${name}: the failing batch`);
      h.db.failStatement = null;
      assert.deepEqual(state(), before, `${name}: nothing of the failed request remains`);
      const batches = submissionBatches();
      assert.equal((await h.submit(email)).status, 202, name);
      assert.equal(submissionBatches() - batches, 1, `${name}: one batch`);
    }
    assert.equal(h.db.count('email_outbox', "entry_id = (SELECT id FROM waitlist_entry ORDER BY created_at LIMIT 1)"), 3, 'the capped submission queued no fourth mail');
  });
});

describe('challenge', () => {
  test('givenDuplicateChallengeToken_whenSubmitting_thenForbidden', async () => {
    const h = new Harness();
    const token = 'stub-pass-reused';
    assert.equal((await h.submit('one@mail.example', { extra: { challengeToken: token } })).status, 202);
    const response = await h.submit('two@mail.example', { extra: { challengeToken: token } });
    assert.equal(response.status, 403);
    assert.equal((await bodyOf(response)).code, 'challenge-failed');
    assert.equal(h.db.count('waitlist_entry'), 1);
  });

  test('givenFailedChallenge_whenSubmitting_thenForbiddenAndNothingStored', async () => {
    const h = new Harness();
    const response = await h.submit('fail@mail.example', { extra: { challengeToken: 'not-a-pass' } });
    assert.equal(response.status, 403);
    assert.equal(h.db.count('waitlist_entry'), 0);
    assert.equal(h.db.count('idempotency_record'), 0);
  });

  test('givenSiteverifyUnreachable_whenSubmitting_thenServiceUnavailableAndNothingStored', async () => {
    const unreachable: ChallengeVerifier = { verify: async () => 'unavailable' };
    const h = new Harness({ verifier: unreachable });
    const response = await h.submit('unreachable@mail.example');
    assert.equal(response.status, 503);
    assert.equal(response.headers.get('Retry-After'), '30');
    for (const table of ['waitlist_entry', 'idempotency_record', 'email_outbox']) assert.equal(h.db.count(table), 0, table);
  });

  test('givenChallengeInput_whenVerified_thenIdempotencyKeyBindsKeyAndBody', async () => {
    const seen: string[] = [];
    const recorder: ChallengeVerifier = { verify: async (input) => { seen.push(input.idempotencyKey); return 'ok'; } };
    const h = new Harness({ verifier: recorder });
    const key = crypto.randomUUID();
    await h.submit('bind@mail.example', { key });
    h.db.sqlite.exec('DELETE FROM idempotency_record');
    await h.submit('bind@mail.example', { key });
    await h.submit('bind-other@mail.example', { key: crypto.randomUUID() });
    assert.match(seen[0]!, /^[0-9a-f]{8}-[0-9a-f]{4}-8[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$/);
    assert.equal(seen[0], seen[1], 'a retry of the same request re-verifies with the same key');
    assert.notEqual(seen[0], seen[2], 'another body gets another key');
  });
});

describe('abuse budgets', () => {
  test('givenTenSubmissionsFromOneIpInAMinute_whenEleventh_thenRateLimitedWithRetryAfter', async () => {
    const h = new Harness();
    for (let index = 0; index < 10; index += 1) assert.equal((await h.submit(`burst${index}@mail.example`)).status, 202);
    const response = await h.submit('burst10@mail.example');
    assert.equal(response.status, 429);
    assert.equal(response.headers.get('Retry-After'), '60');
    assert.equal((await bodyOf(response)).code, 'rate-limited');
    assert.equal(h.db.count('waitlist_entry'), 10);
  });

  test('givenIpSubmitCapReached_whenSubmitting_then429AndNothingStored', async () => {
    const h = new Harness({ env: { BUDGET_IP_SUBMIT_HOUR: '3' } });
    for (let index = 0; index < 3; index += 1) assert.equal((await h.submit(`cap${index}@mail.example`)).status, 202);
    const response = await h.submit('cap3@mail.example');
    assert.equal(response.status, 429);
    assert.ok(Number(response.headers.get('Retry-After')) > 0);
    assert.equal(h.db.count('waitlist_entry'), 3);
    assert.equal(h.db.count('idempotency_record'), 3);
    // Another IP is not limited by this one's counter.
    assert.equal((await h.submit('cap3@mail.example', { ip: '203.0.113.9' })).status, 202);
  });

  test('givenGlobalSubmitCapReached_whenSubmitting_then503WithRetryAfterAndNothingStored', async () => {
    const h = new Harness({ env: { BUDGET_GLOBAL_SUBMIT_HOUR: '2' } });
    assert.equal((await h.submit('g0@mail.example', { ip: '203.0.113.1' })).status, 202);
    assert.equal((await h.submit('g1@mail.example', { ip: '203.0.113.2' })).status, 202);
    const response = await h.submit('g2@mail.example', { ip: '203.0.113.3' });
    assert.equal(response.status, 503);
    assert.ok(Number(response.headers.get('Retry-After')) > 0);
    assert.equal((await bodyOf(response)).code, 'temporarily-unavailable');
    assert.equal(h.db.count('waitlist_entry'), 2);
  });

  test('givenSecondSubmissionWithinCooldown_whenSubmitting_thenNoSecondMail', async () => {
    const h = new Harness();
    await h.submit('cooldown@mail.example');
    h.clock.advance(60_000);
    await h.submit('cooldown@mail.example');
    assert.equal(h.db.count('email_outbox'), 1);
    assert.equal(h.db.count('confirmation_token'), 1);
  });

  test('givenFourthConfirmationForSameAddressToday_whenSubmitting_thenAcceptedWithoutMail', async () => {
    const h = new Harness();
    for (let index = 0; index < 3; index += 1) {
      assert.equal((await h.submit('fourth@mail.example')).status, 202);
      h.clock.advance(3 * 60_000);
    }
    const response = await h.submit('fourth@mail.example');
    assert.equal(response.status, 202);
    assert.deepEqual(await bodyOf(response), { status: 'check-your-inbox', mailDelayed: false });
    assert.equal(h.db.count('email_outbox'), 3);
    assert.equal(h.db.count('confirmation_token', 'used_at IS NULL AND superseded_at IS NULL'), 1);
    // The next UTC day frees the address's budget.
    h.clock.advance(DAY);
    await h.submit('fourth@mail.example');
    assert.equal(h.db.count('email_outbox'), 4);
  });

  test('givenPrefixMailCapReached_whenSubmitting_thenStoredWithoutMail', async () => {
    const h = new Harness({ env: { BUDGET_PREFIX_MAIL_DAY: '2', BUDGET_IP_SUBMIT_HOUR: '50' } });
    await h.submit('p0@mail.example', { ip: '192.0.2.10' });
    await h.submit('p1@mail.example', { ip: '192.0.2.11' });
    const response = await h.submit('p2@mail.example', { ip: '192.0.2.12' });
    assert.equal(response.status, 202);
    assert.equal(h.db.count('waitlist_entry'), 3);
    assert.equal(h.db.count('email_outbox'), 2);
    // Another /24 still gets mail.
    await h.submit('p3@mail.example', { ip: '198.51.100.12' });
    assert.equal(h.db.count('email_outbox'), 3);
  });
});

describe('state transitions of a submission', () => {
  test('givenConfirmedEntry_whenSubmittedAgain_thenNothingChanges', async () => {
    const h = new Harness();
    await h.submit('confirmed@mail.example');
    await confirmEntry(h);
    const before = JSON.stringify(h.db.rows('waitlist_entry'));
    const events = h.db.count('consent_event');
    h.clock.advance(HOUR);
    await h.submit('confirmed@mail.example', { extra: { designPartnerContact: true } });
    assert.equal(JSON.stringify(h.db.rows('waitlist_entry')), before);
    assert.equal(h.db.count('consent_event'), events);
    assert.equal(h.db.count('email_outbox', "status = 'pending'"), 0);
  });

  test('givenSubmissionForAnyState_whenProcessed_thenEpochUnchanged', async () => {
    const h = new Harness();
    const epoch = () => Number(h.entry()!.manage_epoch);
    await h.submit('epoch@mail.example');
    assert.equal(epoch(), 1);
    h.clock.advance(HOUR);
    await h.submit('epoch@mail.example');
    assert.equal(epoch(), 1);
    await confirmEntry(h);
    await h.submit('epoch@mail.example');
    assert.equal(epoch(), 1);
    await h.post('/api/v1/waitlist/unsubscribe', { manageToken: await h.link('manage', 1) });
    await h.submit('epoch@mail.example');
    assert.equal(epoch(), 1, 'a re-join submission leaves the epoch; only its confirmation raises it');
    assert.equal(h.entry()!.status, 'pending');
  });

  test('givenRejoinSubmitted_whenProcessed_thenEarlierAnswersAndConsentEventsDeleted', async () => {
    const h = new Harness();
    await h.submit('rejoin@mail.example', { extra: { designPartnerContact: true } });
    const confirmed = await h.confirmLatest();
    assert.equal((await h.post('/api/v1/waitlist/follow-up', { followUpToken: confirmed.followUpToken, formVersion: 'f1', useCase: 'exploring' })).status, 204);
    assert.equal(h.entry()!.design_partner_contact, 1);
    await h.post('/api/v1/waitlist/unsubscribe', { manageToken: await h.link('manage') });
    h.clock.advance(HOUR);
    await h.submit('rejoin@mail.example');
    const entry = h.entry()!;
    assert.equal(entry.status, 'pending');
    assert.equal(entry.design_partner_contact, 0);
    assert.equal(entry.confirmed_at, null);
    assert.equal(h.db.count('follow_up_answer'), 0);
    assert.equal(h.db.count('follow_up_token'), 0);
    // Only the re-join's own events remain: its submission and the sending of its confirmation mail.
    assert.deepEqual(h.db.rows('consent_event').map((event) => event.kind), ['submitted', 'confirmation_sent']);
    assert.ok(h.db.rows('consent_event').every((event) => Number(event.occurred_at) >= h.clock.now));
    assert.equal(h.db.count('confirmation_token'), 1, 'only the re-join token remains');
  });

  test('givenUnconfirmedSubmission_whenStored_thenNoAnswerOrDesignPartnerChoiceAccepted', async () => {
    const h = new Harness();
    await h.submit('partner@mail.example', { extra: { designPartnerContact: true } });
    assert.equal(h.entry()!.design_partner_contact, 0);
    assert.equal(h.db.count('follow_up_answer'), 0);
    assert.equal(h.db.rows('consent_event')[0]!.purposes, 'waitlist+design_partner');
  });

  test('givenSuppressedAddressResubmitted_whenProcessed_thenStoredWithoutMail', async () => {
    const h = new Harness();
    await h.submit('bounced@mail.example');
    h.db.sqlite.exec('UPDATE waitlist_entry SET suppressed = 1');
    h.clock.advance(HOUR);
    await h.submit('bounced@mail.example');
    assert.equal(h.db.count('email_outbox'), 1, 'no second confirmation mail is queued');
  });
});
