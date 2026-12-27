// The maintainer's link revocation on the recipient's request (ADR-042 decision 6): moves the entry's
// epoch past every epoch its links have carried, so every earlier manage and one-click link answers
// invalid-link; a pending confirmation token stays valid. Reads the address from standard input.
// On production: --environment production --remote, first without and then with --execute (./waitlist/approval.ts).
// Usage: printf '%s\n' "$ADDRESS" | node tools/waitlist-revoke.ts --keys FILE [--config …] [--environment NAME --remote] [--execute]
//          [--worker-closed-without-restore] [--persist-to DIR]
import { parseArgs } from 'node:util';
import { revokeLinks } from '../worker/src/ops.ts';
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
  const rows = await entriesOf(tool, normalised.address, 'id');
  let revoked = 0;
  if (rows.length > 0) {
    if (!approved(values, withdrawal(values, `revoke ${rows.length}`), { entriesToRevoke: rows.length, entriesUnreadable: readable.unreadable })) return;
    await requireNoRestore(tool, workerClosed);
  }
  for (const row of rows) {
    if (await revokeLinks(tool.db, tool.config, String(row.id), Date.now())) revoked += 1;
  }
  report({ revoked });
  const ids = new Set(rows.map((row) => String(row.id)));
  if (revoked < rows.length || (await entriesOf(tool, normalised.address, 'id')).some((row) => !ids.has(String(row.id)))) throw new ToolError('the entry changed meanwhile: run the tool again');
  requireNoneHidden(readable, revoked, 'revoked');
});
