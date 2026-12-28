// Queues one beta_update mail of a registered template version for every CONFIRMED, unsuppressed
// entry that has none yet (MW-D31: by hand, never automated, never from a personal mailbox). The Worker's cron sends
// them through the outbox with its pre-send re-check and send budget, over several days when the budget
// needs them. The tool refuses more than the budget has room for; new sign-ups use the same budget first,
// so look for `given_up` updates in the status afterwards. Prints the count queued.
// A run mails only the people without a mail of this template, so a mailing that stopped half way can be
// run again. The record of who has it is the outbox, whose rows are deleted 30 days after they end: a
// mailing can be continued for half of that time only, and one that left no record gets a warning. A person who
// left and joined again has no record either and gets the template again.
// On production: --environment production --remote, first without and then with --execute (./waitlist/approval.ts).
// Usage: node tools/waitlist-send.ts --keys FILE --template VERSION [--config …] [--environment NAME --remote] [--execute] [--persist-to DIR]
import { parseArgs } from 'node:util';
import { TEMPLATES } from '../worker/src/legal.generated.ts';
import { DAY } from '../worker/src/config.ts';
import { queueBetaUpdate, UPDATE_DAYS, updateCapacity, updateDays, updateRecipients } from '../worker/src/ops.ts';
import { approved, CHANGE_OPTIONS } from './waitlist/approval.ts';
import { main, open, optionsOf, report, requireNoRestore, requireReadable, ToolError, unreadableEntries } from './waitlist/lib.ts';

await main(async () => {
  const { values } = parseArgs({ options: { ...CHANGE_OPTIONS, template: { type: 'string' } } });
  if (values.keys === undefined || values.template === undefined) throw new ToolError('--keys FILE and --template VERSION are required');
  const template = TEMPLATES[values.template];
  if (template === undefined || template.kind !== 'beta_update') throw new ToolError('--template must be a registered beta_update template version (legal/notices.json)');
  const tool = await open(optionsOf(values));
  if (template.placeholder && tool.config.environment === 'production') throw new ToolError('a placeholder template is never sent on production');
  await requireNoRestore(tool);
  requireReadable(await unreadableEntries(tool));
  const now = Date.now();
  const recordMs = tool.config.retention.outboxMetadataMs;
  const { missing, queued: alreadyQueued, firstQueuedAt } = await updateRecipients(tool.db, values.template);
  if (firstQueuedAt !== null && now - firstQueuedAt >= recordMs / 2) {
    throw new ToolError(`this mailing started ${recordMs / 2 / DAY} or more days ago, and soon nobody can tell who had it: use a new template version`);
  }
  if (alreadyQueued === 0) console.error(`no mail of this template is on record, and records last ${recordMs / DAY} days: go on only if it was never sent`);
  if (missing === 0) {
    report({ queued: 0, alreadyQueued });
    return;
  }
  const capacity = await updateCapacity(tool.db, tool.config, now);
  const days = updateDays(tool.config, now);
  if (missing > capacity) throw new ToolError(`the send budget has room for at most ${capacity} updates in ${days} days${days < UPDATE_DAYS ? ', before the waitlist ends' : ''}, not ${missing}: nothing was queued`);
  if (!approved(values, `send ${missing}`, { mailsToQueue: missing, capacity, alreadyQueued })) return;
  await requireNoRestore(tool);
  if ((await updateRecipients(tool.db, values.template)).missing !== missing) throw new ToolError('the number of recipients changed meanwhile: nothing was queued; run the tool again');
  report({ queued: await queueBetaUpdate(tool.db, values.template, Date.now()) });
});
