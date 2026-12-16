// Queues one beta_update mail of a registered template version for every CONFIRMED, unsuppressed
// entry (MW-D31: by hand, never automated, never from a personal mailbox). The Worker's cron sends
// them through the outbox with its pre-send re-check and send budget. Prints the count queued.
// Usage: node tools/waitlist-send.ts --keys FILE --template VERSION [--config …] [--remote] [--persist-to DIR]
import { parseArgs } from 'node:util';
import { TEMPLATES } from '../worker/src/legal.generated.ts';
import { queueBetaUpdate } from '../worker/src/ops.ts';
import { COMMON_OPTIONS, main, open, report, ToolError } from './waitlist/lib.ts';

await main(async () => {
  const { values } = parseArgs({ options: { ...COMMON_OPTIONS, template: { type: 'string' } } });
  if (values.keys === undefined || values.template === undefined) throw new ToolError('--keys FILE and --template VERSION are required');
  const template = TEMPLATES[values.template];
  if (template === undefined || template.kind !== 'beta_update') throw new ToolError('--template must be a registered beta_update template version (legal/notices.json)');
  const tool = await open({ config: values.config, keys: values.keys, remote: values.remote, persistTo: values['persist-to'] ?? null });
  if (template.placeholder && tool.config.environment === 'production') throw new ToolError('a placeholder template is never sent on production');
  report({ queued: await queueBetaUpdate(tool.db, values.template, Date.now()) });
});
