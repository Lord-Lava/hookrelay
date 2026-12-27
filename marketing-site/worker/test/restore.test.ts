// The restore procedure of ADR-042 decision 10 (plan 11.9; PRIV-9, SEC-10): a D1 Time Travel restore
// rewinds the database, and the procedure keeps every erasure, unsubscribe and suppression, resends
// nothing, revives no retired link or superseded token and keeps nothing past its retention.
import assert from 'node:assert/strict';
import { describe, test } from 'node:test';
import { DAY, HOUR, loadConfig } from '../src/config.ts';
import { queueBetaUpdate, revokeLinks } from '../src/ops.ts';
import { applyAfterRestore, checkRestorePoint, exportForRestore, parseExport, RestoreRefused } from '../src/restore.ts';
import { Harness } from './harness.ts';
import { rewind, snapshot, type Snapshot } from './timetravel.ts';

const oneClick = (h: Harness, token: string) =>
  h.fetch(h.request(`/api/v1/waitlist/unsubscribe/${token}`, { body: 'List-Unsubscribe=One-Click', headers: { 'Content-Type': 'application/x-www-form-urlencoded' } }));

/** Marks the restore point, runs `after`, then exports, rewinds to the point and applies steps 2 to 6. */
async function restoreAround(h: Harness, after: () => Promise<void>): Promise<{ point: number }> {
  h.clock.advance(60_000);
  const point = h.clock.now;
  const copy: Snapshot = snapshot(h.db);
  h.clock.advance(60_000);
  await after();
  h.clock.advance(60_000);
  const exported = parseExport(JSON.parse(JSON.stringify(await exportForRestore(h.db, h.clock.now))));
  rewind(h.db, copy);
  await applyAfterRestore(h.db, await loadConfig(h.env), exported, point, h.clock.now);
  return { point };
}

async function confirmed(h: Harness, email = 'restore@mail.example'): Promise<void> {
  await h.submit(email);
  assert.equal((await h.confirmLatest()).httpStatus, 200);
}

/** A confirmed entry that unsubscribed and submitted again: a pending re-join, its mail at epoch 2. */
async function pendingRejoin(h: Harness): Promise<{ oldOneClick: string; rejoinOneClick: string }> {
  await confirmed(h);
  const oldOneClick = await h.link('unsubscribe');
  await h.post('/api/v1/waitlist/unsubscribe', { manageToken: await h.link('manage') });
  h.clock.advance(HOUR);
  await h.submit('restore@mail.example');
  const rejoinOneClick = (await h.captured()).at(-1)!.oneClickToken!;
  assert.match(rejoinOneClick, /\.2\./);
  return { oldOneClick, rejoinOneClick };
}

describe('withdrawals survive a restore', () => {
  test('givenRestoreBeforeUnsubscribe_whenLedgerReapplied_thenEntryUnsubscribedAndNoMailQueued', async () => {
    const h = new Harness({ hold: true });
    await h.submit('restore@mail.example');
    await h.cron();
    await h.confirmLatest();
    await queueBetaUpdate(h.db, 'beta-update-t1-placeholder', h.clock.now);
    await restoreAround(h, async () => {
      await h.post('/api/v1/waitlist/unsubscribe', { manageToken: await h.link('manage') });
    });
    assert.equal(h.entry()!.status, 'unsubscribed');
    assert.equal(h.db.count('email_outbox', "status IN ('pending', 'sending')"), 0);
    await h.cron();
    assert.equal((await h.captured()).filter((mail) => mail.kind === 'beta_update').length, 0);
  });

  test('givenRestoreBeforeErasure_whenLedgerReapplied_thenEntryGone', async () => {
    const h = new Harness();
    await confirmed(h);
    await restoreAround(h, async () => {
      await h.post('/api/v1/waitlist/erasure', { manageToken: await h.link('manage') });
    });
    assert.equal(h.db.count('waitlist_entry'), 0);
    assert.equal(h.db.count('consent_event'), 0);
    assert.equal(h.db.count('withdrawal_ledger', "kind = 'erased'"), 1);
  });

  test('givenRestoreBeforeSuppression_whenLedgerReapplied_thenSuppressedAndMailCancelled', async () => {
    const h = new Harness({ hold: true });
    await h.submit('restore@mail.example');
    await restoreAround(h, async () => {
      h.db.sqlite.exec("INSERT INTO withdrawal_ledger SELECT email_hash, email_hash_version, 'suppressed', 1, 99999999999999 FROM waitlist_entry");
    });
    assert.equal(h.entry()!.suppressed, 1);
    assert.equal(h.db.count('email_outbox', "status = 'pending'"), 0);
  });

  test('givenRestoredOutboxRows_whenRestoreCompletes_thenCancelled', async () => {
    const h = new Harness({ hold: true });
    await h.submit('restore@mail.example');
    await restoreAround(h, async () => {
      await h.cron(); // the mail was sent after the restore point: the restored row must not be sent again
    });
    const row = h.db.rows('email_outbox')[0]!;
    assert.equal(row.status, 'cancelled');
    assert.equal(row.last_error_code, 'restore_cancelled');
    assert.equal(row.params_ciphertext, null);
    const before = (await h.captured()).length;
    await h.cron();
    assert.equal((await h.captured()).length, before, 'nothing is resent');
  });

  test('givenLedgerRowDeletedAfterRestorePoint_whenRestoreCompletes_thenRestoredLedgerEqualsExport', async () => {
    const h = new Harness();
    await h.submit('restore@mail.example');
    await h.post('/api/v1/waitlist/erasure', { manageToken: await h.link('manage') });
    await h.submit('other@mail.example');
    let exported: unknown[] = [];
    await restoreAround(h, async () => {
      h.db.sqlite.exec('DELETE FROM withdrawal_ledger');
      exported = h.db.rows('withdrawal_ledger');
    });
    assert.deepEqual(h.db.rows('withdrawal_ledger'), exported);
  });

  test('givenEntryPurgedByRetentionAfterRestorePoint_whenRestoreCompletes_thenDeletedBeforeReopen', async () => {
    const h = new Harness();
    await h.submit('restore@mail.example');
    h.clock.advance(7 * DAY - 2 * 60_000);
    await restoreAround(h, async () => {
      await h.cron('17 3 * * *');
      assert.equal(h.db.count('waitlist_entry'), 0);
    });
    assert.equal(h.db.count('waitlist_entry'), 0);
  });

  test('givenEntryUnsubscribedByRestore_whenPurgeAfterComputed_thenNotLaterThanRestoredValue', async () => {
    const h = new Harness();
    await h.submit('restore@mail.example');
    const restoredPurge = Number(h.entry()!.purge_after);
    h.clock.advance(6 * DAY + 12 * HOUR); // half a day before the pending entry's own end
    await restoreAround(h, async () => {
      await h.post('/api/v1/waitlist/unsubscribe', { manageToken: await h.link('manage') });
    });
    assert.equal(h.entry()!.status, 'unsubscribed');
    assert.equal(Number(h.entry()!.purge_after), restoredPurge, 'a pending entry keeps its earlier end');
  });

  test('givenConfirmedEntryUnsubscribedAfterRestorePoint_whenRestoreCompletes_thenPurgedOneDayAfterTheUnsubscribe', async () => {
    const h = new Harness();
    await confirmed(h);
    let unsubscribedAt = 0;
    await restoreAround(h, async () => {
      await h.post('/api/v1/waitlist/unsubscribe', { manageToken: await h.link('manage') });
      unsubscribedAt = h.clock.now;
    });
    assert.equal(h.entry()!.status, 'unsubscribed');
    assert.equal(Number(h.entry()!.purge_after), unsubscribedAt + DAY, 'the twelve months end one day after the unsubscribe');
  });

  test('givenRepeatedUnsubscribe_whenRestoreReappliesRow_thenPurgeAfterCountedFromFirstUnsubscribe', async () => {
    const h = new Harness();
    await confirmed(h);
    let first = 0;
    await restoreAround(h, async () => {
      await h.post('/api/v1/waitlist/unsubscribe', { manageToken: await h.link('manage') });
      first = h.clock.now;
      h.clock.advance(6 * HOUR);
      await h.post('/api/v1/waitlist/unsubscribe', { manageToken: await h.link('manage') });
    });
    assert.equal(Number(h.entry()!.unsubscribed_at), first);
    assert.equal(Number(h.entry()!.purge_after), first + DAY);
  });

  test('givenRestoreLeavesUnsubscribedEntryWithoutRow_whenStepFourRuns_thenRowWrittenAtUnsubscribedAt', async () => {
    const h = new Harness();
    await confirmed(h);
    await h.post('/api/v1/waitlist/unsubscribe', { manageToken: await h.link('manage') });
    const unsubscribedAt = Number(h.entry()!.unsubscribed_at);
    await restoreAround(h, async () => {
      h.db.sqlite.exec('DELETE FROM withdrawal_ledger'); // the row expired after the restore point
    });
    const row = h.db.rows('withdrawal_ledger')[0]!;
    assert.equal(row.kind, 'unsubscribed');
    assert.equal(Number(row.recorded_at), unsubscribedAt);
    assert.equal(Number(row.expires_at), unsubscribedAt + 8 * DAY);
  });

  test('givenRejoinConfirmedBeforeRestorePoint_whenLedgerReapplied_thenEntryStaysConfirmed', async () => {
    const h = new Harness();
    await pendingRejoin(h);
    await h.confirmLatest();
    await restoreAround(h, async () => undefined);
    assert.equal(h.entry()!.status, 'confirmed');
    assert.equal(Number(h.entry()!.manage_epoch), 2);
  });
});

describe('links and tokens stay retired', () => {
  test('givenRestoreBeforeRejoinConfirmation_whenRestoreCompletes_thenOldEpochLinksStayInvalid', async () => {
    const h = new Harness();
    const { oldOneClick } = await pendingRejoin(h);
    await restoreAround(h, async () => {
      await h.confirmLatest();
    });
    assert.equal(h.entry()!.status, 'unsubscribed');
    assert.equal((await oneClick(h, oldOneClick)).status, 400);
  });

  test('givenRejoinConfirmedAfterRestorePoint_whenRestoreCompletes_thenUnsubscribedAndLatestMailLinksAnswer', async () => {
    const h = new Harness();
    const { rejoinOneClick } = await pendingRejoin(h);
    await restoreAround(h, async () => {
      await h.confirmLatest();
    });
    const entry = h.entry()!;
    assert.equal(entry.status, 'unsubscribed');
    assert.equal(Number(entry.manage_epoch), 2);
    assert.equal(h.db.count('withdrawal_ledger', "kind = 'unsubscribed'"), 1, 'a row so a later restore cannot bring it back');
    assert.equal((await oneClick(h, rejoinOneClick)).status, 200);
  });

  test('givenRejoinCancelledThenRejoinConfirmedAfterRestorePoint_whenRestoreCompletes_thenRestoredTokenSuperseded', async () => {
    const h = new Harness({ hold: true });
    await h.submit('restore@mail.example');
    await h.cron();
    await h.confirmLatest();
    await h.post('/api/v1/waitlist/unsubscribe', { manageToken: await h.link('manage') });
    h.clock.advance(HOUR);
    await h.submit('restore@mail.example');
    const restoredToken = await h.latestConfirmToken();
    await restoreAround(h, async () => {
      await oneClick(h, await h.link('unsubscribe', 2)); // cancels the re-join (epoch 2)
      h.clock.advance(HOUR);
      await h.submit('restore@mail.example'); // a new re-join
      await h.cron();
      await h.confirmLatest(); // confirmed at epoch 3
    });
    assert.equal(Number(h.entry()!.manage_epoch), 3);
    assert.equal(h.entry()!.status, 'unsubscribed');
    assert.equal((await h.post('/api/v1/waitlist/confirmations', { token: restoredToken })).status, 410);
  });

  test('givenPendingRejoinAtRestorePoint_whenRestoreCompletes_thenRejoinEndedAndLatestMailLinksAnswer', async () => {
    const h = new Harness();
    const { rejoinOneClick, oldOneClick } = await pendingRejoin(h);
    const unsubscribedAt = Number(h.db.rows('withdrawal_ledger')[0]!.recorded_at);
    await restoreAround(h, async () => undefined);
    const entry = h.entry()!;
    assert.equal(entry.status, 'unsubscribed');
    assert.equal(Number(entry.manage_epoch), 2, 'one past its raised epoch: the epoch of its latest mail');
    assert.equal(Number(entry.unsubscribed_at), unsubscribedAt, 'the row keeps the start of the UNSUBSCRIBED period');
    assert.equal(h.db.count('confirmation_token', 'used_at IS NULL AND superseded_at IS NULL'), 0);
    assert.equal((await oneClick(h, oldOneClick)).status, 400);
    assert.equal((await oneClick(h, rejoinOneClick)).status, 200);
  });

  test('givenRejoinSubmittedAfterRestorePoint_whenRestoreCompletes_thenUnsubscribedAndRejoinMailLinksAnswer', async () => {
    const h = new Harness();
    await confirmed(h);
    await h.post('/api/v1/waitlist/unsubscribe', { manageToken: await h.link('manage') });
    let rejoinOneClick = '';
    await restoreAround(h, async () => {
      await h.submit('restore@mail.example');
      rejoinOneClick = (await h.captured()).at(-1)!.oneClickToken!;
    });
    assert.equal(h.entry()!.status, 'unsubscribed');
    assert.equal(Number(h.entry()!.manage_epoch), 2, 'the restored UNSUBSCRIBED entry moves to the epoch of the lost re-join\'s mail');
    assert.equal((await oneClick(h, rejoinOneClick)).status, 200);
  });

  test('givenRestoreAppliedTwice_whenSecondApplyCompletes_thenEpochsUnchangedAndLatestMailLinksAnswer', async () => {
    const h = new Harness();
    const { rejoinOneClick, oldOneClick } = await pendingRejoin(h);
    h.clock.advance(60_000);
    const point = h.clock.now;
    const copy = snapshot(h.db);
    h.clock.advance(120_000);
    // The export knows the entry as a pending re-join, whose latest mail carries epoch 2.
    const exported = parseExport(JSON.parse(JSON.stringify(await exportForRestore(h.db, h.clock.now))));
    rewind(h.db, copy);
    const config = await loadConfig(h.env);
    await applyAfterRestore(h.db, config, exported, point, h.clock.now);
    const first = JSON.stringify(h.db.rows('waitlist_entry'));
    const ledger = JSON.stringify(h.db.rows('withdrawal_ledger'));
    // A retry after a timeout or a crash mid-apply runs the same steps again.
    await applyAfterRestore(h.db, config, exported, point, h.clock.now);
    assert.equal(JSON.stringify(h.db.rows('waitlist_entry')), first);
    assert.equal(JSON.stringify(h.db.rows('withdrawal_ledger')), ledger);
    assert.equal(Number(h.entry()!.manage_epoch), 2);
    assert.equal((await oneClick(h, rejoinOneClick)).status, 200, 'the newest mail\'s link still answers');
    assert.equal((await oneClick(h, oldOneClick)).status, 400);
  });

  test('givenSendsAfterRestorePoint_whenRestoreCompletes_thenGlobalSendCountersNotRewound', async () => {
    const h = new Harness();
    await h.submit('counted@mail.example');
    const sent = () => Number(h.db.sqlite.prepare("SELECT coalesce(sum(count), 0) AS n FROM rate_counter WHERE scope = 'global_send_hour'").get()!.n);
    const before = sent();
    await restoreAround(h, async () => {
      for (const name of ['c1', 'c2', 'c3']) await h.submit(`${name}@mail.example`);
    });
    assert.equal(sent(), before + 3, 'the sends after the point still count');
  });

  test('givenErasureAfterRestorePoint_whenRestoreCompletes_thenItsSendCountersGoToo', async () => {
    const h = new Harness();
    await h.submit('counters@mail.example');
    assert.equal(h.db.count('rate_counter', "scope = 'email_send_day'"), 1);
    await restoreAround(h, async () => {
      await h.post('/api/v1/waitlist/erasure', { manageToken: await h.link('manage') });
    });
    assert.equal(h.db.count('waitlist_entry'), 0);
    assert.equal(h.db.count('rate_counter', "scope = 'email_send_day'"), 0);
  });

  test('givenErasureBeforeRestorePointAndNewEntry_whenRestoreCompletes_thenTheNewEntrysSendCountersStay', async () => {
    const h = new Harness();
    await h.submit('again@mail.example');
    await h.post('/api/v1/waitlist/erasure', { manageToken: await h.link('manage') });
    h.clock.advance(5 * 60_000);
    await h.submit('again@mail.example');
    assert.equal(h.db.count('rate_counter', "scope = 'email_send_day'"), 1);
    await restoreAround(h, async () => undefined);
    assert.equal(h.db.count('waitlist_entry'), 1);
    assert.equal(h.db.count('rate_counter', "scope = 'email_send_day'"), 1, 'the per-address cap of the new entry is kept');
  });

  test('givenRestoreBeforeRevocation_whenRestoreCompletes_thenRevokedLinksStayInvalid', async () => {
    const h = new Harness();
    await confirmed(h);
    const old = await h.link('unsubscribe');
    await restoreAround(h, async () => {
      await revokeLinks(h.db, await loadConfig(h.env), String(h.entry()!.id), h.clock.now);
    });
    assert.equal(Number(h.entry()!.manage_epoch), 2);
    assert.equal((await oneClick(h, old)).status, 400);
    assert.equal(h.entry()!.status, 'confirmed');
  });

  test('givenRestore_whenCompleted_thenEpochNeverLowered', async () => {
    const h = new Harness();
    await confirmed(h);
    await revokeLinks(h.db, await loadConfig(h.env), String(h.entry()!.id), h.clock.now);
    await revokeLinks(h.db, await loadConfig(h.env), String(h.entry()!.id), h.clock.now);
    await restoreAround(h, async () => {
      h.db.sqlite.exec('UPDATE waitlist_entry SET manage_epoch = 2'); // an exported epoch below the restored one
    });
    assert.equal(Number(h.entry()!.manage_epoch), 3, 'the restored epoch is kept when the exported one is lower');
  });
});

describe('the restore tool checks', () => {
  test('givenRestorePointBeforeHashVersionChange_whenRestoreRequested_thenRefused', () => {
    const now = Date.UTC(2026, 11, 20);
    assert.throws(() => checkRestorePoint(now - 3 * DAY, now - 2 * DAY, now, 7 * DAY), RestoreRefused);
    assert.throws(() => checkRestorePoint(now - 8 * DAY, 0, now, 7 * DAY), RestoreRefused);
    assert.throws(() => checkRestorePoint(now + 1, 0, now, 7 * DAY), RestoreRefused);
    assert.doesNotThrow(() => checkRestorePoint(now - DAY, now - 2 * DAY, now, 7 * DAY));
  });

  test('givenExportFile_whenParsed_thenOnlyHashesIdsEpochsAndTimesAccepted', async () => {
    const h = new Harness();
    await confirmed(h);
    await h.post('/api/v1/waitlist/unsubscribe', { manageToken: await h.link('manage') });
    const exported = await exportForRestore(h.db, h.clock.now);
    const text = JSON.stringify(exported);
    assert.ok(!text.includes('restore@mail.example'));
    assert.doesNotThrow(() => parseExport(JSON.parse(text)));
    assert.throws(() => parseExport({ ...exported, ledger: [{ ...exported.ledger[0], emailHash: 'restore@mail.example' }] }), RestoreRefused);
    assert.throws(() => parseExport({ ...exported, format: 'other' }), RestoreRefused);
    assert.throws(() => parseExport({ ...exported, sendCounters: [{ scope: 'email_send_day', bucket: 'x', windowStart: 0, count: 1, expiresAt: 0 }] }), RestoreRefused);
    assert.throws(() => parseExport({ ...exported, sendCounters: undefined }), RestoreRefused);
  });
});
