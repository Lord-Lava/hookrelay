// Retention (MW-Q15 decided 2026-12-16; plan 11.9; PRIV-2): the configured periods, their exact
// boundaries per table, an idempotent cleanup, no extension by sending mail, the preview's daily
// purge and the ledger's longer window when Time Travel grows.
import assert from 'node:assert/strict';
import { describe, test } from 'node:test';
import { stubVerifier } from '../src/challenge.ts';
import { DAY, HOUR, loadConfig } from '../src/config.ts';
import { queueBetaUpdate } from '../src/ops.ts';
import { extendLedgerExpiry, retentionCleanup } from '../src/retention.ts';
import { DAILY_CRON } from '../src/scheduled.ts';
import { addMonths, dayOf } from '../src/time.ts';
import { Harness, T0 } from './harness.ts';

async function cleanupAt(h: Harness, at: number): Promise<Record<string, number>> {
  return retentionCleanup(h.db, await loadConfig(h.env), at);
}

describe('periods and boundaries', () => {
  test('givenRetentionDayPassed_whenCronRuns_thenPendingEntriesAndTokensDeleted', async () => {
    const h = new Harness();
    await h.submit('pending@mail.example');
    h.clock.advance(7 * DAY);
    await h.cron(DAILY_CRON);
    for (const table of ['waitlist_entry', 'confirmation_token', 'consent_event', 'email_outbox']) assert.equal(h.db.count(table), 0, table);
  });

  // One row per table, with the instant its period ends; the cleanup keeps it 1 ms before and deletes it at the boundary.
  const cases: [string, (h: Harness) => Promise<{ table: string; boundary: number }>][] = [
    ['pending entry: 7 days after its last token', async (h) => {
      await h.submit('b-pending@mail.example');
      return { table: 'waitlist_entry', boundary: T0 + 7 * DAY };
    }],
    ['confirmed entry: 12 months after its confirmation', async (h) => {
      await h.submit('b-confirmed@mail.example');
      h.clock.advance(HOUR);
      await h.confirmLatest();
      return { table: 'waitlist_entry', boundary: addMonths(T0 + HOUR, 12) };
    }],
    ['unsubscribed entry: 30 days', async (h) => {
      await h.submit('b-unsub@mail.example');
      await h.confirmLatest();
      h.clock.advance(HOUR);
      await h.post('/api/v1/waitlist/unsubscribe', { manageToken: await h.link('manage') });
      return { table: 'waitlist_entry', boundary: T0 + HOUR + 30 * DAY };
    }],
    ['outbox metadata: 30 days after its terminal state', async (h) => {
      await h.submit('b-outbox@mail.example');
      await h.confirmLatest();
      h.db.sqlite.exec(`UPDATE waitlist_entry SET purge_after = ${T0 + 400 * DAY}`);
      return { table: 'email_outbox', boundary: T0 + 30 * DAY };
    }],
    ['idempotency record: 24 hours', async (h) => {
      await h.submit('b-idem@mail.example');
      return { table: 'idempotency_record', boundary: T0 + 24 * HOUR };
    }],
    ['withdrawal ledger erased row: the Time Travel window plus one day', async (h) => {
      await h.submit('b-erased@mail.example');
      await h.post('/api/v1/waitlist/erasure', { manageToken: await h.link('manage') });
      return { table: 'withdrawal_ledger', boundary: T0 + 8 * DAY };
    }],
    ['withdrawal ledger suppressed row: 12 months', async (h) => {
      await h.submit('b-supp@mail.example');
      h.db.sqlite.exec('UPDATE waitlist_entry SET suppressed = 1');
      await h.post('/api/v1/waitlist/erasure', { manageToken: await h.link('manage') });
      h.db.sqlite.exec("DELETE FROM withdrawal_ledger WHERE kind = 'erased'");
      return { table: 'withdrawal_ledger', boundary: addMonths(T0, 12) };
    }],
    ['funnel aggregates: 24 months', async (h) => {
      h.db.sqlite.prepare("INSERT INTO funnel_daily VALUES (?, 'submitted', 3)").run(dayOf(T0));
      return { table: 'funnel_daily', boundary: Date.parse(`${dayOf(addMonths(T0, 24))}T00:00:00Z`) + DAY };
    }],
    ['confirmation token: 48 hours', async (h) => {
      await h.submit('b-token@mail.example');
      h.db.sqlite.exec(`UPDATE waitlist_entry SET purge_after = ${T0 + 400 * DAY}`);
      return { table: 'confirmation_token', boundary: T0 + 48 * HOUR };
    }],
  ];
  for (const [name, setup] of cases) {
    test(`givenEntryAtRetentionBoundary_whenCronRuns_thenDeletedOnlyFromBoundary (${name})`, async () => {
      const h = new Harness();
      const { table, boundary } = await setup(h);
      const before = h.db.count(table);
      assert.ok(before > 0);
      await cleanupAt(h, boundary - 1);
      assert.equal(h.db.count(table), before, 'kept 1 ms before the boundary');
      await cleanupAt(h, boundary);
      assert.equal(h.db.count(table), before - 1, 'deleted at the boundary');
    });
  }

  test('givenCounters_whenCleanupRuns_thenSubjectCountersAfter24HoursAndSendCountersAfter32Days', async () => {
    const h = new Harness();
    await h.submit('counters@mail.example');
    const scopes = () => h.db.rows('rate_counter').map((row) => String(row.scope)).sort();
    assert.deepEqual(scopes(), ['email_send_day', 'global_send_day', 'global_send_hour', 'global_submit_hour', 'ip_submit_hour', 'prefix_submit_day']);
    const hourEnd = T0 - (T0 % HOUR) + HOUR;
    const dayEnd = T0 - (T0 % DAY) + DAY;
    await cleanupAt(h, hourEnd + 24 * HOUR);
    assert.deepEqual(scopes(), ['email_send_day', 'global_send_day', 'global_send_hour', 'prefix_submit_day']);
    await cleanupAt(h, dayEnd + 24 * HOUR);
    assert.deepEqual(scopes(), ['global_send_day', 'global_send_hour']);
    await cleanupAt(h, dayEnd - DAY + 32 * DAY);
    assert.deepEqual(scopes(), []);
  });

  test('givenRetentionCronRunTwice_whenSecondRunCompletes_thenNothingFurtherChanges', async () => {
    const h = new Harness();
    await h.submit('twice-a@mail.example');
    await h.submit('twice-b@mail.example');
    await h.confirmLatest();
    h.clock.advance(8 * DAY);
    const first = await cleanupAt(h, h.clock.now);
    assert.ok(Object.values(first).some((count) => count > 0));
    const tables = ['waitlist_entry', 'email_outbox', 'rate_counter', 'withdrawal_ledger', 'idempotency_record', 'funnel_daily', 'consent_event'];
    const state = tables.map((table) => JSON.stringify(h.db.rows(table)));
    const second = await cleanupAt(h, h.clock.now);
    assert.ok(Object.values(second).every((count) => count === 0));
    assert.deepEqual(tables.map((table) => JSON.stringify(h.db.rows(table))), state);
  });

  test('givenBetaUpdateSentToConfirmedEntry_whenRetentionComputed_thenPurgeAfterUnchanged', async () => {
    const h = new Harness();
    await h.submit('kept@mail.example');
    await h.confirmLatest();
    const purge = h.entry()!.purge_after;
    h.clock.advance(30 * DAY);
    await queueBetaUpdate(h.db, 'beta-update-t0-placeholder', h.clock.now);
    await h.cron();
    assert.equal((await h.captured()).filter((mail) => mail.kind === 'beta_update').length, 1);
    assert.equal(h.entry()!.purge_after, purge, 'sending a mail never extends retention');
  });

  test('givenRetentionPeriodsConfigured_whenCronRuns_thenConfiguredPeriodsApplied', async () => {
    const h = new Harness({ env: { RETENTION_PENDING_DAYS: '2', RETENTION_CONFIRMED_MONTHS: '3', RETENTION_UNSUBSCRIBED_DAYS: '5' } });
    await h.submit('short@mail.example');
    assert.equal(h.entry()!.purge_after, T0 + 2 * DAY);
    await h.confirmLatest();
    assert.equal(h.entry()!.purge_after, addMonths(T0, 3));
    await h.post('/api/v1/waitlist/unsubscribe', { manageToken: await h.link('manage') });
    assert.equal(h.entry()!.purge_after, T0 + 5 * DAY);
    h.clock.advance(5 * DAY);
    await h.cron(DAILY_CRON);
    assert.equal(h.db.count('waitlist_entry'), 0);
  });

  test('givenUnsubscribe_whenCleanupIsDaysAway_thenNoFurtherMailAtOnce', async () => {
    const h = new Harness({ hold: true });
    await h.submit('stop@mail.example');
    await h.cron();
    await h.confirmLatest();
    await h.post('/api/v1/waitlist/unsubscribe', { manageToken: await h.link('manage') });
    assert.equal(await queueBetaUpdate(h.db, 'beta-update-t0-placeholder', h.clock.now), 0, 'the send tool queues nothing for the address');
    await h.cron();
    assert.equal((await h.captured()).filter((mail) => mail.kind === 'beta_update').length, 0);
  });
});

describe('the schema gate', () => {
  test('givenSchemaBelowMinimum_whenCronRuns_thenNeitherDispatchNorCleanupRuns', async () => {
    const h = new Harness({ hold: true });
    await h.submit('schema-cron@mail.example');
    h.db.sqlite.exec('DELETE FROM schema_version');
    h.clock.advance(8 * DAY);
    h.logs.length = 0;
    await h.cron();
    await h.cron(DAILY_CRON);
    assert.equal((await h.captured()).length, 0, 'no mail is dispatched');
    assert.equal(h.db.count('waitlist_entry'), 1, 'no retention cleanup runs');
    assert.deepEqual(h.logs.map((line) => (JSON.parse(line) as { route: string; outcome: string })).map(({ route, outcome }) => `${route}:${outcome}`), ['cron:schema:skipped', 'cron:schema:skipped']);
  });
});

describe('preview and the ledger window', () => {
  test('givenPreviewDatabase_whenDailyCronRuns_thenEmptied', async () => {
    const h = new Harness({ verifier: stubVerifier(), env: { ENVIRONMENT: 'preview', SITE_ORIGIN: 'https://marketing-preview.example.workers.dev', CHALLENGE_VERIFIER: 'turnstile', TURNSTILE_SECRET: 'placeholder-not-a-secret', EMAIL_HASH_KEY_ID: 'prev-1', EMAIL_ENC_KEY_ID: 'prev-1', MANAGE_LINK_KEY_ID: 'prev-1', CAPTURE_KEY_ID: 'prev-1' } });
    for (const name of ['EMAIL_HASH_KEYS', 'EMAIL_ENC_KEYS', 'MANAGE_LINK_KEYS', 'CAPTURE_KEYS']) {
      const ring = JSON.parse(String(h.env[name])) as Record<string, string>;
      h.env[name] = JSON.stringify({ 'prev-1': ring['dev-1'] });
    }
    const response = await h.post('/api/v1/waitlist', h.submission('preview@example.com'), { Origin: 'https://marketing-preview.example.workers.dev', 'Idempotency-Key': crypto.randomUUID() });
    assert.equal(response.status, 202);
    await h.post('/api/v1/waitlist/erasure', { manageToken: 'm1.1.x' }, { Origin: 'https://marketing-preview.example.workers.dev' });
    h.db.sqlite.prepare("INSERT INTO withdrawal_ledger VALUES (randomblob(32), 1, 'erased', 1, 9999999999999)").run();
    await h.cron(DAILY_CRON);
    for (const table of ['waitlist_entry', 'withdrawal_ledger', 'idempotency_record', 'rate_counter', 'funnel_daily', 'captured_mail', 'email_outbox', 'consent_event']) {
      assert.equal(h.db.count(table), 0, table);
    }
    assert.equal(h.db.count('schema_version'), 1);
  });

  test('givenTimeTravelWindowGrows_whenLedgerExtended_thenErasedAndUnsubscribedRowsGetTheNewPeriod', async () => {
    const h = new Harness();
    await h.submit('window@mail.example');
    await h.post('/api/v1/waitlist/unsubscribe', { manageToken: await h.link('manage') });
    h.db.sqlite.prepare("INSERT INTO withdrawal_ledger VALUES (randomblob(32), 1, 'suppressed', ?, ?)").run(T0, addMonths(T0, 12));
    const before = h.db.rows('withdrawal_ledger').find((row) => row.kind === 'unsubscribed')!;
    assert.equal(await extendLedgerExpiry(h.db, 31 * DAY), 1);
    const after = h.db.rows('withdrawal_ledger');
    assert.equal(Number(after.find((row) => row.kind === 'unsubscribed')!.expires_at), Number(before.recorded_at) + 31 * DAY);
    assert.equal(Number(after.find((row) => row.kind === 'suppressed')!.expires_at), addMonths(T0, 12), 'suppressed rows keep their 12 months');
    assert.equal(await extendLedgerExpiry(h.db, 31 * DAY), 0, 'a second run changes nothing');
    assert.equal(await extendLedgerExpiry(h.db, 8 * DAY), 0, 'a shorter period never shortens a row');
  });

  test('givenLedgerPeriodRaised_whenDailyCronRuns_thenRowsWrittenUnderTheOldPeriodOutliveIt', async () => {
    const h = new Harness({ env: { TIME_TRAVEL_WINDOW_DAYS: '30', RETENTION_LEDGER_WITHDRAWAL_DAYS: '31' } });
    // A row written while the window was 7 days: its expiry is 8 days after the withdrawal.
    h.db.sqlite.prepare("INSERT INTO withdrawal_ledger VALUES (randomblob(32), 1, 'erased', ?, ?)").run(T0, T0 + 8 * DAY);
    h.clock.advance(DAY);
    await h.cron(DAILY_CRON);
    h.clock.advance(9 * DAY);
    await h.cron(DAILY_CRON);
    assert.equal(h.db.count('withdrawal_ledger'), 1, 'kept past its old expiry');
    assert.equal(Number(h.db.rows('withdrawal_ledger')[0]!.expires_at), T0 + 31 * DAY);
  });
});
