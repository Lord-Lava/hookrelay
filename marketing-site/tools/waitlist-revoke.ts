// The maintainer's link revocation on the recipient's request (ADR-042 decision 6): moves the entry's
// epoch past every epoch its links have carried, so every earlier manage and one-click link answers
// invalid-link; a pending confirmation token stays valid. Reads the address from standard input.
// Usage: printf '%s\n' "$ADDRESS" | node tools/waitlist-revoke.ts --keys FILE [--config …] [--remote] [--persist-to DIR]
import { parseArgs } from 'node:util';
import { revokeLinks } from '../worker/src/ops.ts';
import { normaliseEmail } from '../worker/src/validate.ts';
import { COMMON_OPTIONS, entriesOf, main, open, readStdinLine, report, ToolError } from './waitlist/lib.ts';

await main(async () => {
  const { values } = parseArgs({ options: COMMON_OPTIONS });
  if (values.keys === undefined) throw new ToolError('--keys FILE is required');
  const normalised = normaliseEmail(readStdinLine());
  if (!normalised.ok) throw new ToolError('standard input is not a valid address');
  const tool = await open({ config: values.config, keys: values.keys, remote: values.remote, persistTo: values['persist-to'] ?? null });
  let revoked = 0;
  for (const row of await entriesOf(tool, normalised.address, 'id')) {
    if (await revokeLinks(tool.db, tool.config, String(row.id), Date.now())) revoked += 1;
  }
  report({ revoked });
});
