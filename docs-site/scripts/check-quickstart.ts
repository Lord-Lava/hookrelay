// The static check of the quickstart's commands (docs/DEVELOPER_DOCS_PLAN.md Section 5.3, DD.3).
//
// Usage (from docs-site/, after the build): node scripts/check-quickstart.ts [--dist DIR]
//
// Reads the built quickstart page and fails when its command blocks (scripts/lib/quickstart.ts) are
// missing, out of order or have another shape; when an export line sets anything but the documented
// placeholders; when a command reads a variable its export line does not set; or when the curl
// command no longer sends POST /v1/events with the headers and body the contract declares (the
// checks of scripts/check-requests.ts for the sendEvent operation). The scripted run executes these
// same commands against a stack (scripts/verify-docs-quickstart.py); this check fails a broken page
// on every build, before any stack runs.
import { readFileSync } from 'node:fs';
import path from 'node:path';
import { parseArgs } from 'node:util';
import { checkSample } from './check-requests.ts';
import { report, SITE_ROOT } from './lib/paths.ts';
import { commandProblems, quickstartCommands } from './lib/quickstart.ts';
import { reference, type Reference } from '../src/reference/model.ts';

/** Every problem of a built quickstart page against the reference. */
export function check(html: string, model: Reference): string[] {
  const { commands, problems } = quickstartCommands(html);
  const sendEvent = model.operations.find((operation) => operation.operationId === 'sendEvent');
  if (sendEvent === undefined) return [...problems, 'quickstart: the public API has no sendEvent operation'];
  return [...problems, ...commandProblems(commands, (text) => checkSample('the quickstart\'s send-event command', 'curl', text, sendEvent, model))];
}

export function main(argv: string[] = process.argv.slice(2)): number {
  const { values } = parseArgs({ args: argv, options: { dist: { type: 'string', default: path.join(SITE_ROOT, 'dist') } } });
  let html: string;
  try {
    html = readFileSync(path.join(values.dist, 'quickstart', 'index.html'), 'utf8');
  } catch {
    return report('quickstart', [`quickstart: no built page at ${path.join(values.dist, 'quickstart', 'index.html')}; build the site first`]);
  }
  return report('quickstart', check(html, reference()));
}

if (import.meta.main) {
  process.exitCode = main();
}
