// Personal data at rest and in logs (plan SEC-5, SEC-6, PRIV-3, PRIV-4; ADR-042 decisions 5 and 11):
// a full flow with sentinel values, then every TEXT and BLOB column of every table and every log
// line is searched for them; and an erasure leaves no address-derived value except the ledger's.
import assert from 'node:assert/strict';
import { describe, test } from 'node:test';
import { fromBase64Url, randomBytes, toBase64Url, toHex } from '../src/crypto.ts';
import { Harness, ORIGIN } from './harness.ts';

function contains(haystack: Uint8Array, needle: Uint8Array): boolean {
  if (needle.length === 0 || needle.length > haystack.length) return false;
  outer: for (let index = 0; index <= haystack.length - needle.length; index += 1) {
    for (let offset = 0; offset < needle.length; offset += 1) if (haystack[index + offset] !== needle[offset]) continue outer;
    return true;
  }
  return false;
}

/** Every value of every column of every table, as bytes (text as UTF-8; integers as decimal text). */
function columns(h: Harness): { where: string; value: Uint8Array }[] {
  const out: { where: string; value: Uint8Array }[] = [];
  const tables = h.db.sqlite.prepare("SELECT name FROM sqlite_master WHERE type = 'table' AND name NOT LIKE 'sqlite_%'").all() as { name: string }[];
  for (const { name } of tables) {
    for (const row of h.db.rows(name)) {
      for (const [column, value] of Object.entries(row)) {
        if (value === null) continue;
        const bytes = value instanceof Uint8Array ? value : new TextEncoder().encode(String(value));
        out.push({ where: `${name}.${column}`, value: bytes });
      }
    }
  }
  return out;
}

describe('sentinels', () => {
  test('givenSentinelValues_whenFlowRuns_thenNoLogLineOrColumnContainsThem', async () => {
    const h = new Harness();
    const tag = toHex(randomBytes(6));
    const email = `sentinel.${tag}@mail.example`;
    const ip = '203.0.113.77';
    const agent = `SentinelAgent/${tag}`;
    const challenge = `stub-pass-${tag}`;
    const key = crypto.randomUUID();
    const headers = { 'User-Agent': agent, 'CF-Connecting-IP': ip };
    assert.equal((await h.post('/api/v1/waitlist', h.submission(email, { challengeToken: challenge }), { ...headers, 'Idempotency-Key': key })).status, 202);
    const mail = (await h.captured())[0]!;
    const confirmed = await (await h.post('/api/v1/waitlist/confirmations', { token: mail.confirmToken }, headers)).json() as { followUpToken: string };
    assert.equal((await h.post('/api/v1/waitlist/follow-up', { followUpToken: confirmed.followUpToken, formVersion: 'f1', useCase: 'exploring', receiverRegion: 'india' }, headers)).status, 204);
    await h.cron();
    assert.equal((await h.fetch(h.request(`/api/v1/waitlist/unsubscribe/${mail.oneClickToken}`, { body: 'List-Unsubscribe=One-Click', headers: { 'Content-Type': 'application/x-www-form-urlencoded', ...headers } }))).status, 200);

    const text = [email, email.toUpperCase(), ip, agent, challenge, key, mail.confirmToken!, confirmed.followUpToken, mail.manageToken!, mail.oneClickToken!, `sentinel.${tag}`];
    const raw = [fromBase64Url(mail.confirmToken!)!, fromBase64Url(confirmed.followUpToken)!];
    const encoder = new TextEncoder();
    const values = columns(h).filter((column) => !column.where.startsWith('captured_mail.'));
    for (const { where, value } of values) {
      for (const sentinel of text) assert.ok(!contains(value, encoder.encode(sentinel)), `${where} holds a sentinel`);
      for (const sentinel of raw) assert.ok(!contains(value, sentinel), `${where} holds a raw token`);
    }
    // The capture sink is ciphertext only: no sentinel in clear there either.
    for (const { where, value } of columns(h).filter((column) => column.where.startsWith('captured_mail.'))) {
      for (const sentinel of text) assert.ok(!contains(value, encoder.encode(sentinel)), `${where} holds a sentinel in clear`);
    }
    for (const line of h.logs) {
      for (const sentinel of [...text, ORIGIN]) assert.ok(!line.includes(sentinel), 'a log line holds a sentinel or a URL');
      assert.ok(!line.includes(toBase64Url(raw[0]!)));
    }
    assert.ok(h.logs.length >= 4);
  });
});

describe('erasure covers every store', () => {
  test('givenErasure_whenCompleted_thenNoStoreHoldsAddressDerivedValueExceptLedger', async () => {
    const h = new Harness();
    const email = 'erase.everything@mail.example';
    await h.submit(email);
    const mail = (await h.captured())[0]!;
    const { followUpToken } = await (await h.post('/api/v1/waitlist/confirmations', { token: mail.confirmToken })).json() as { followUpToken: string };
    await h.post('/api/v1/waitlist/follow-up', { followUpToken, formVersion: 'f1', monthlyVolume: 'lt_100k' });
    const hash = h.entry()!.email_hash as Uint8Array;
    const sendBuckets = h.db.rows('rate_counter').filter((row) => row.scope === 'email_send_day').map((row) => row.bucket as Uint8Array);
    assert.equal(sendBuckets.length, 1);
    assert.equal((await h.post('/api/v1/waitlist/erasure', { manageToken: mail.manageToken })).status, 200);
    for (const table of ['waitlist_entry', 'consent_event', 'confirmation_token', 'follow_up_token', 'follow_up_answer', 'email_outbox', 'captured_mail']) {
      assert.equal(h.db.count(table), 0, table);
    }
    for (const { where, value } of columns(h)) {
      if (where.startsWith('withdrawal_ledger.')) continue;
      assert.ok(!contains(value, hash), `${where} holds the address hash`);
      for (const bucket of sendBuckets) assert.ok(!contains(value, bucket), `${where} holds the address's counter bucket`);
    }
    assert.deepEqual(h.db.rows('withdrawal_ledger').map((row) => row.kind), ['erased']);
    // The idempotency record outlives the erasure, but holds only keyed HMACs of the key and the request.
    for (const row of h.db.rows('idempotency_record')) assert.ok(!contains(row.fingerprint as Uint8Array, hash));
  });

  test('givenSuppressedAddress_whenErased_thenSuppressedLedgerRowKept', async () => {
    const h = new Harness();
    await h.submit('bounce@mail.example');
    h.db.sqlite.exec('UPDATE waitlist_entry SET suppressed = 1');
    await h.post('/api/v1/waitlist/erasure', { manageToken: await h.link('manage') });
    assert.deepEqual(h.db.rows('withdrawal_ledger').map((row) => row.kind).sort(), ['erased', 'suppressed']);
  });
});

describe('consent events', () => {
  test('givenFlow_whenAudited_thenEventsCompleteWithNoticeTemplateAndProviderId', async () => {
    const h = new Harness();
    await h.submit('consent@mail.example', { extra: { designPartnerContact: true } });
    await h.confirmLatest();
    const events = h.db.rows('consent_event');
    assert.deepEqual(events.map((event) => event.kind), ['submitted', 'confirmation_sent', 'confirmed']);
    const sent = events[1]!;
    assert.equal(sent.channel, 'system');
    assert.equal(sent.template_version, 'confirm-t0-placeholder');
    assert.match(String(sent.provider_message_id), /^capture-/);
    assert.ok(events.every((event) => event.purposes === 'waitlist+design_partner' && event.notice_version === 'n0-placeholder'));
    assert.equal(h.entry()!.design_partner_contact, 1, 'the design-partner choice takes effect at the confirmation');
  });

  test('givenConsentEventUpdate_whenAttempted_thenAppendOnlyTriggerAborts', async () => {
    const h = new Harness();
    await h.submit('append@mail.example');
    assert.throws(() => h.db.sqlite.exec("UPDATE consent_event SET purposes = 'waitlist+design_partner'"), /append-only/);
  });
});
