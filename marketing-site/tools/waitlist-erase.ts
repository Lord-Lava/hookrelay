// Erasure on request by email (plan 11.9): reads the address from standard input (never argv), hashes
// it under every version of the key ring, and erases each entry found as the API's erasure does (every
// store, the hash-only `erased` ledger row). Prints how many entries were erased; never the address.
// Usage: printf '%s\n' "$ADDRESS" | node tools/waitlist-erase.ts --keys FILE [--config …] [--remote] [--persist-to DIR]
import { parseArgs } from 'node:util';
import { randomBytes } from '../worker/src/crypto.ts';
import { eraseEntry } from '../worker/src/ops.ts';
import { bytes, int } from '../worker/src/sql.ts';
import { emailSendBucket } from '../worker/src/subjects.ts';
import { normaliseEmail } from '../worker/src/validate.ts';
import { COMMON_OPTIONS, entriesOf, main, open, readStdinLine, report, ToolError } from './waitlist/lib.ts';

await main(async () => {
  const { values } = parseArgs({ options: COMMON_OPTIONS });
  if (values.keys === undefined) throw new ToolError('--keys FILE is required');
  const normalised = normaliseEmail(readStdinLine());
  if (!normalised.ok) throw new ToolError('standard input is not a valid address');
  const tool = await open({ config: values.config, keys: values.keys, remote: values.remote, persistTo: values['persist-to'] ?? null });
  let erased = 0;
  for (const row of await entriesOf(tool, normalised.address, 'id, email_hash, manage_epoch')) {
    const done = await eraseEntry(tool.db, tool.config, {
      id: String(row.id), epoch: int(row.manage_epoch)!, req: randomBytes(16), now: Date.now(), sendBucket: await emailSendBucket(tool.config, bytes(row.email_hash)!),
    });
    if (done) erased += 1;
  }
  report({ erased });
});
