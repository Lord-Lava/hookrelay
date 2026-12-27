// Erasure on request by email (plan 11.9): reads the address from standard input (never argv), hashes
// it under every version of the key ring, and erases each entry found as the API's erasure does (every
// store, the hash-only `erased` ledger row). Prints how many entries were erased; never the address.
// On production: --environment production --remote, first without and then with --execute (./waitlist/approval.ts).
// Usage: printf '%s\n' "$ADDRESS" | node tools/waitlist-erase.ts --keys FILE [--config …] [--environment NAME --remote] [--execute]
//          [--worker-closed-without-restore] [--persist-to DIR]
import { parseArgs } from 'node:util';
import { randomBytes } from '../worker/src/crypto.ts';
import { eraseEntry } from '../worker/src/ops.ts';
import { bytes, int } from '../worker/src/sql.ts';
import { emailSendBucket } from '../worker/src/subjects.ts';
import { normaliseEmail } from '../worker/src/validate.ts';
import { approved, withdrawal, WITHDRAWAL_OPTIONS } from './waitlist/approval.ts';
import { entriesOf, main, open, optionsOf, readStdinLine, report, requireNoneHidden, requireNoRestore, ToolError, unreadableEntries } from './waitlist/lib.ts';

await main(async () => {
  const { values } = parseArgs({ options: WITHDRAWAL_OPTIONS });
  const options = optionsOf(values);
  const normalised = normaliseEmail(readStdinLine());
  if (!normalised.ok) throw new ToolError('standard input is not a valid address');
  const workerClosed = values['worker-closed-without-restore'];
  withdrawal(values, '');
  const tool = await open(options);
  await requireNoRestore(tool, workerClosed);
  const readable = await unreadableEntries(tool);
  const rows = await entriesOf(tool, normalised.address, 'id, email_hash, manage_epoch');
  let erased = 0;
  if (rows.length > 0) {
    if (!approved(values, withdrawal(values, `erase ${rows.length}`), { entriesToErase: rows.length, entriesUnreadable: readable.unreadable })) return;
    await requireNoRestore(tool, workerClosed);
  }
  for (const row of rows) {
    const done = await eraseEntry(tool.db, tool.config, {
      id: String(row.id), epoch: int(row.manage_epoch)!, req: randomBytes(16), now: Date.now(), sendBucket: await emailSendBucket(tool.config, bytes(row.email_hash)!),
    });
    if (done) erased += 1;
  }
  report({ erased });
  if (values.environment === 'production') console.error('reminder: an earlier export may still hold this address: delete those files (the export register lists them)');
  // The person may have joined again, or the entry may have changed, while the question waited.
  if ((await entriesOf(tool, normalised.address, 'id')).length > 0) throw new ToolError('an entry of this address is still there: run the tool again');
  requireNoneHidden(readable, erased, 'erased');
});
