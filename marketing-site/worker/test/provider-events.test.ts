// POST /api/v1/provider-events (SEC-20; plan 11.8): only an event the provider signed, recently and over
// exactly these bytes, is read; a hard bounce, a complaint or a suppressed send of this sender's mail
// suppresses the address and cancels its queued mail; everything else changes nothing.
import assert from 'node:assert/strict';
import { createHmac } from 'node:crypto';
import { describe, test } from 'node:test';
import { DAY, MINUTE } from '../src/config.ts';
import { randomBytes, toBase64Url } from '../src/crypto.ts';
import { addressesToSuppress, isSigned, MAX_EVENT_BYTES, TOLERANCE_MS } from '../src/handlers/provider-events.ts';
import { hmacKey } from '../src/crypto.ts';
import { SENDER_ADDRESS, sender } from '../src/mail.ts';
import { webhookSecretBytes } from '../src/resend-credentials.ts';
import { bodyOf, Harness } from './harness.ts';
import { signedEvent } from './provider.ts';

const PATH = '/api/v1/provider-events';

function harness(options: { hold?: boolean; limits?: { RL_PROVIDER_EVENTS: number }; env?: Record<string, unknown> } = {}): Harness {
  const fetcher = (async () => new Response(JSON.stringify({ id: crypto.randomUUID() }))) as typeof fetch;
  return new Harness({ ...options, fetcher, env: {
    MAIL_TRANSPORT: 'resend', RESEND_API_KEY: `re_test_${'k'.repeat(24)}`, RESEND_BASE_URL: 'http://127.0.0.1:9',
    PROVIDER_EVENTS_KEY: `whsec_${Buffer.from(randomBytes(24)).toString('base64')}`, ...options.env,
  } });
}

const event = (to: string, change: Record<string, unknown> = {}, data: Record<string, unknown> = {}) => ({
  type: 'email.bounced', created_at: '2026-12-16T10:00:00.000Z', ...change,
  data: { email_id: crypto.randomUUID(), from: sender(), to: [to], subject: 'Confirm', tags: { a: 'b' }, bounce: { type: 'Permanent', subType: 'General', message: 'x', diagnosticCode: ['smtp; 550'] }, ...data },
});

async function post(h: Harness, body: unknown, change: { headers?: Record<string, string>; at?: number; secret?: string; id?: string } = {}): Promise<Response> {
  const signed = signedEvent(change.secret ?? String(h.env.PROVIDER_EVENTS_KEY), body, change.at ?? h.clock.now, change.id);
  return h.fetch(h.request(PATH, { body: signed.body, headers: { ...signed.headers, ...change.headers } }));
}

const suppressed = (h: Harness) => ({
  entries: h.db.count('waitlist_entry', 'suppressed = 1'), ledger: h.db.count('withdrawal_ledger', "kind = 'suppressed'"),
});
const NOTHING = { entries: 0, ledger: 0 };

// ==================== WHAT AN EVENT DOES ====================

describe('a signed event', () => {
  const kinds: [string, Record<string, unknown>][] = [
    ['a permanent bounce', {}], ['a complaint', { type: 'email.complained' }], ['a send the provider suppressed', { type: 'email.suppressed' }],
  ];
  for (const [name, change] of kinds) {
    test(`givenHardBounceNotice_whenProcessed_thenEntrySuppressedAndQueuedMailCancelled (${name})`, async () => {
      const h = harness({ hold: true });
      await h.submit('bounced@mail.example');
      const purge = h.entry()!.purge_after;
      const response = await post(h, event('Bounced@mail.example', change));
      assert.equal(response.status, 200);
      assert.deepEqual(await bodyOf(response), { status: 'received' });
      assert.deepEqual(suppressed(h), { entries: 1, ledger: 1 });
      const [row] = h.db.rows('email_outbox');
      assert.equal(row!.status, 'cancelled');
      assert.equal(row!.last_error_code, 'suppressed');
      assert.equal(row!.params_ciphertext, null);
      assert.equal(h.entry()!.purge_after, purge, 'the retention does not move');
      // The same address again: no mail, now or later.
      h.clock.advance(DAY);
      await h.submit('bounced@mail.example');
      assert.equal(h.db.count('email_outbox'), 1);
    });
  }

  test('givenSameEventTwice_whenProcessed_thenNothingMoreChanges', async () => {
    const h = harness({ hold: true });
    await h.submit('twice@mail.example');
    const body = event('twice@mail.example');
    await post(h, body, { id: 'msg_same' });
    const state = () => JSON.stringify([h.db.rows('waitlist_entry'), h.db.rows('withdrawal_ledger').map(({ expires_at: _, ...row }) => row), h.db.rows('email_outbox')]);
    const before = state();
    h.clock.advance(5 * MINUTE);
    assert.equal((await post(h, body, { id: 'msg_same' })).status, 200);
    assert.equal(state(), before);
  });

  test('givenLaterComplaint_whenProcessed_thenTheSuppressionLastsTwelveMonthsFromIt', async () => {
    const h = harness({ hold: true });
    await h.submit('later@mail.example');
    await post(h, event('later@mail.example'));
    h.clock.now = Date.UTC(2027, 10, 16);
    await post(h, event('later@mail.example', { type: 'email.complained' }));
    assert.equal(h.db.rows('withdrawal_ledger')[0]!.expires_at, Date.UTC(2028, 10, 16));
  });

  test('givenEventForAnErasedAddress_whenProcessed_thenOnlyTheHashOnlyLedgerRow', async () => {
    const h = harness();
    await h.submit('gone@mail.example');
    await h.post('/api/v1/waitlist/erasure', { manageToken: await h.link('manage') });
    await post(h, event('gone@mail.example', { type: 'email.complained' }));
    assert.deepEqual(suppressed(h), { entries: 0, ledger: 1 });
    await h.submit('gone@mail.example');
    assert.equal(h.db.count('email_outbox'), 0, 'no mail after a complaint, also for a new entry');
  });

  test('givenEntryUnderAnOlderHashVersion_whenProcessed_thenSuppressedToo', async () => {
    const h = harness({ hold: true });
    await h.submit('older@mail.example');
    const ring = JSON.parse(String(h.env.EMAIL_HASH_KEYS)) as Record<string, string>;
    const rotated = harness({ env: { ...h.env, EMAIL_HASH_KEYS: JSON.stringify({ ...ring, 'dev-2': toBase64Url(randomBytes(32)) }), EMAIL_HASH_KEY_ID: 'dev-2' } });
    const signed = signedEvent(String(h.env.PROVIDER_EVENTS_KEY), event('older@mail.example'), rotated.clock.now);
    assert.equal((await rotated.worker.fetch(rotated.request(PATH, signed), { ...rotated.env, DB: h.db }, rotated.ctx())).status, 200);
    assert.deepEqual(suppressed(h), { entries: 1, ledger: 2 });
  });

  const ignored: [string, unknown][] = [
    ['a soft bounce', event('kept@mail.example', {}, { bounce: { type: 'Transient', subType: 'MailboxFull' } })],
    ['an undetermined bounce', event('kept@mail.example', {}, { bounce: { type: 'Undetermined' } })],
    ['a delivery', event('kept@mail.example', { type: 'email.delivered' })],
    ["another sender's mail in the same account", event('kept@mail.example', { type: 'email.complained' }, { from: 'Product <no-reply@notify.product.example>' })],
    ['a display name that imitates the sender', event('kept@mail.example', { type: 'email.complained' }, { from: `"${SENDER_ADDRESS}" <x@other.example>` })],
    ['no recipient', event('kept@mail.example', {}, { to: 'kept@mail.example' })],
    ['an unknown shape', ['email.bounced']],
  ];
  for (const [name, body] of ignored) {
    test(`givenOtherEvent_whenProcessed_thenAcceptedAndNothingChanged (${name})`, async () => {
      const h = harness({ hold: true });
      await h.submit('kept@mail.example');
      assert.equal((await post(h, body)).status, 200);
      assert.deepEqual(suppressed(h), NOTHING);
      assert.equal(h.db.rows('email_outbox')[0]!.status, 'pending');
    });
  }

  test('givenDatabaseFailure_whenProcessed_thenUnavailableSoTheProviderRepeatsIt', async () => {
    const h = harness({ hold: true });
    await h.submit('again@mail.example');
    h.db.failNextBatch = true;
    assert.equal((await post(h, event('again@mail.example'))).status, 503);
    assert.deepEqual(suppressed(h), NOTHING);
    assert.equal((await post(h, event('again@mail.example'))).status, 200);
    assert.deepEqual(suppressed(h), { entries: 1, ledger: 1 });
  });
});

// ==================== WHAT IS REFUSED ====================

describe('an event that is not proven', () => {
  test('givenUnsignedProviderEvent_whenPosted_thenUnauthorizedAndNothingChanged', async () => {
    const h = harness({ hold: true });
    await h.submit('safe@mail.example');
    const body = event('safe@mail.example');
    const other = `whsec_${Buffer.from(randomBytes(24)).toString('base64')}`;
    const cases: [string, Parameters<typeof post>[2]][] = [
      ['another key', { secret: other }],
      ['no signature', { headers: { 'svix-signature': '' } }],
      ['another version only', { headers: { 'svix-signature': 'v2,AAAA' } }],
      ['no id', { headers: { 'svix-id': '' } }],
      ['another id', { headers: { 'svix-id': 'msg_other' } }],
      ['too old', { at: h.clock.now - TOLERANCE_MS - 1000 }],
      ['from the future', { at: h.clock.now + TOLERANCE_MS + 1000 }],
      ['another time', { headers: { 'svix-timestamp': String(Math.floor(h.clock.now / 1000) - 1) } }],
    ];
    for (const [name, change] of cases) {
      const response = await post(h, body, change);
      assert.equal(response.status, 401, name);
      assert.equal((await bodyOf(response)).code, 'invalid-signature', name);
    }
    assert.deepEqual(suppressed(h), NOTHING);
    assert.equal(h.db.rows('email_outbox')[0]!.status, 'pending');
  });

  test('givenChangedBody_whenPosted_thenUnauthorized', async () => {
    const h = harness();
    const signed = signedEvent(String(h.env.PROVIDER_EVENTS_KEY), event('a@mail.example'), h.clock.now);
    assert.equal((await h.fetch(h.request(PATH, { body: `${signed.body} `, headers: signed.headers }))).status, 401);
  });

  test('givenSeveralSignatures_whenOneIsTheProviders_thenAccepted', async () => {
    const h = harness();
    const signed = signedEvent(String(h.env.PROVIDER_EVENTS_KEY), event('a@mail.example'), h.clock.now);
    const headers = { ...signed.headers, 'svix-signature': `v1,${Buffer.alloc(32).toString('base64')} v2,x ${signed.headers['svix-signature']}` };
    assert.equal((await h.fetch(h.request(PATH, { body: signed.body, headers }))).status, 200);
  });

  test('givenDocumentedExample_whenVerified_thenTheSignatureMatches', async () => {
    // The worked example of docs.svix.com/receiving/verifying-payloads/how-manual (read 2026-12-27).
    const key = await hmacKey(webhookSecretBytes(['whsec_', 'plJ3nmyCDGBKInavdOK15jsl'].join(''))!);
    const headers = new Headers({ 'svix-id': 'msg_loFOjxBNrRLzqYUf', 'svix-timestamp': '1731705121', 'svix-signature': 'v1,rAvfW3dJ/X/qxhsaXPOyyCGmRKsaKWcsNccKXlIktD0=' });
    const body = new TextEncoder().encode('{"event_type":"ping","data":{"success":true}}');
    assert.equal(await isSigned(key, headers, body, 1731705121_000), true);
    assert.equal(await isSigned(key, headers, body, 1731705121_000 + TOLERANCE_MS + 1), false);
  });

  test('givenNoProvider_whenPosted_thenTheRouteDoesNotExist', async () => {
    const h = new Harness();
    const response = await h.fetch(h.request(PATH, { body: '{}', headers: { 'Content-Type': 'application/json' } }));
    assert.equal(response.status, 404);
    assert.equal((await bodyOf(response)).code, 'not-found');
  });

  test('givenLargeEvent_whenPosted_thenReadUpToItsOwnLimit', async () => {
    const h = harness();
    assert.equal((await post(h, event('a@mail.example', {}, { subject: 'x'.repeat(20_000) }))).status, 200);
    assert.equal((await post(h, event('a@mail.example', {}, { subject: 'x'.repeat(MAX_EVENT_BYTES) }))).status, 413);
  });

  test('givenMaintenanceMode_whenPosted_thenUnavailable', async () => {
    const h = harness({ env: { MAINTENANCE_MODE: 'on' } });
    assert.equal((await post(h, event('a@mail.example'))).status, 503);
  });
});

test('givenEvents_whenLogged_thenNoAddressOrSignature', async () => {
  const h = harness();
  await post(h, event('sentinel-address@mail.example'));
  await post(h, event('sentinel-address@mail.example'), { headers: { 'svix-id': 'msg_other' } });
  assert.equal(h.logs.length, 2);
  for (const line of h.logs) assert.ok(!/@|sentinel|svix|msg_|whsec_|v1,/.test(line));
});

test('givenEventWithManyRecipients_whenRead_thenValidAddressesOnly', () => {
  assert.deepEqual(addressesToSuppress(event('x', {}, { to: ['A@mail.example', 'not an address', 7] }) as never), ['a@mail.example']);
});

test('givenHelperSignature_whenComputedByNode_thenTheDocumentedConstruction', () => {
  // The test helper signs independently of the Worker's code.
  const secret = `whsec_${Buffer.from('k'.repeat(24)).toString('base64')}`;
  const signed = signedEvent(secret, { a: 1 }, 1_700_000_000_000, 'msg_1');
  assert.equal(signed.headers['svix-signature'], `v1,${createHmac('sha256', Buffer.from('k'.repeat(24))).update('msg_1.1700000000.{"a":1}').digest('base64')}`);
});
