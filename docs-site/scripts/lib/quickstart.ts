// The commands of the quickstart page as the built page shows them (docs/DEVELOPER_DOCS_PLAN.md
// Section 5.3, "Scripted test"). The page wraps each command a reader runs in an element
// `data-quickstart-command="<id>"`; its text is taken from the copy button's `data-code`, which is
// exactly what a reader copies (Expressive Code writes each line break as U+007F). The scripted run
// (e2e-quickstart/quickstart.spec.ts) executes these commands with only the documented placeholders
// replaced by the run's values, and scripts/check-quickstart.ts checks them on every build, so a
// command that no longer matches the contract fails before any stack runs.
import { origins, wireContract } from '../../src/brand.ts';
import { decodeEntities } from './html.ts';

/** The page's command blocks, in the order a reader runs them. */
export const QUICKSTART_BLOCKS = ['environment', 'send-event', 'captured-request', 'verify'] as const;
export type QuickstartBlock = (typeof QUICKSTART_BLOCKS)[number];

export interface QuickstartCommand {
  id: QuickstartBlock;
  text: string;
}

/**
 * The value each exported variable has on the page: a documented placeholder (Section 6.5), or, for
 * the idempotency key, the page's example ID, which the run keeps.
 */
export const PAGE_VALUES: Readonly<Record<string, string>> = {
  API_BASE: origins.api,
  API_KEY: wireContract.apiKeyPlaceholder,
  WEBHOOK_SECRET: `${wireContract.signingSecretPrefix}<your secret>`,
  WEBHOOK_ID: '<webhook-id>',
  WEBHOOK_TIMESTAMP: '<webhook-timestamp>',
  WEBHOOK_SIGNATURE: '<webhook-signature>',
};

/** The variables each export block defines, in order. */
export const EXPORTS: Readonly<Partial<Record<QuickstartBlock, readonly string[]>>> = {
  environment: ['API_BASE', 'API_KEY', 'IDEMPOTENCY_KEY'],
  'captured-request': ['WEBHOOK_SECRET', 'WEBHOOK_ID', 'WEBHOOK_TIMESTAMP', 'WEBHOOK_SIGNATURE'],
};

/** The command each export block's variables are for. */
const USES: Readonly<Record<'send-event' | 'verify', QuickstartBlock>> = { 'send-event': 'environment', verify: 'captured-request' };
/**
 * The verify block exactly: the OpenSSL sample with its five arguments, or with the sixth, the time
 * to check the timestamp against, and the success line only when verify.sh exits 0. Anything else
 * (a `;`, `|| true`, a second command) could print the success line for a bad signature.
 */
const VERIFY_COMMAND = /^sh verify\.sh "\$WEBHOOK_SECRET" "\$WEBHOOK_ID" "\$WEBHOOK_TIMESTAMP" body\.json "\$WEBHOOK_SIGNATURE"(?: "\$WEBHOOK_TIMESTAMP")? && echo 'signature verified'$/;

/** The idempotency keys the contract accepts (docs/openapi.yaml, the Idempotency-Key parameter). */
const IDEMPOTENCY_KEY = /^[A-Za-z0-9._:-]{1,128}$/;

/** The commands of a built quickstart page, and the problems of its structure. */
export function quickstartCommands(html: string): { commands: QuickstartCommand[]; problems: string[] } {
  const problems: string[] = [];
  const starts = [...html.matchAll(/<div data-quickstart-command="([^"]*)">/g)];
  const commands: QuickstartCommand[] = [];
  starts.forEach((start, index) => {
    const id = start[1]!;
    const segment = html.slice(start.index, starts[index + 1]?.index ?? html.length);
    const codes = [...segment.matchAll(/\bdata-code="([^"]*)"/g)];
    if (!(QUICKSTART_BLOCKS as readonly string[]).includes(id)) {
      problems.push(`quickstart: an unknown command block "${id}"`);
      return;
    }
    if (codes.length !== 1) {
      problems.push(`quickstart: the block ${id} has ${codes.length} code blocks with a copy button instead of one`);
      return;
    }
    commands.push({ id: id as QuickstartBlock, text: decodeEntities(codes[0]![1]!).replaceAll('\u007f', '\n') });
  });
  const ids = commands.map((command) => command.id);
  if (problems.length === 0 && JSON.stringify(ids) !== JSON.stringify(QUICKSTART_BLOCKS)) {
    problems.push(`quickstart: the command blocks are [${ids.join(', ')}] instead of [${QUICKSTART_BLOCKS.join(', ')}]`);
  }
  return { commands, problems };
}

/** The variables an `export NAME='value' ...` line sets, or null when the line has another shape. */
export function exportedValues(text: string): [string, string][] | null {
  const match = /^export((?: [A-Z][A-Z_]*='[^'\n]*')+)$/.exec(text);
  if (match === null) return null;
  return [...match[1]!.matchAll(/ ([A-Z][A-Z_]*)='([^'\n]*)'/g)].map((entry) => [entry[1]!, entry[2]!]);
}

/** The shell variables a command reads ($NAME or ${NAME}). */
export function usedVariables(text: string): string[] {
  return [...new Set([...text.matchAll(/\$\{?([A-Z][A-Z_]*)\}?/g)].map((match) => match[1]!))].sort();
}

/**
 * The problems of the page's commands apart from the request itself: each export block sets exactly
 * its variables to their documented page values, and each command reads exactly the variables of
 * its export block. `checkRequest` checks the send-event command against the contract (in the gate,
 * scripts/check-requests.ts's checkSample for the sendEvent operation).
 */
export function commandProblems(commands: readonly QuickstartCommand[], checkRequest: (text: string) => string[]): string[] {
  const problems: string[] = [];
  const byId = new Map(commands.map((command) => [command.id, command.text]));
  for (const [id, names] of Object.entries(EXPORTS) as [QuickstartBlock, readonly string[]][]) {
    const text = byId.get(id);
    if (text === undefined) continue;
    const values = exportedValues(text);
    if (values === null) {
      problems.push(`quickstart: ${id} is not one line export NAME='value' ...`);
      continue;
    }
    if (JSON.stringify(values.map(([name]) => name)) !== JSON.stringify(names)) {
      problems.push(`quickstart: ${id} exports [${values.map(([name]) => name).join(', ')}] instead of [${names.join(', ')}]`);
    }
    for (const [name, value] of values) {
      if (name === 'IDEMPOTENCY_KEY') {
        if (!IDEMPOTENCY_KEY.test(value)) problems.push(`quickstart: ${id} sets IDEMPOTENCY_KEY to a value the contract refuses`);
      } else if (PAGE_VALUES[name] !== value) {
        problems.push(`quickstart: ${id} sets ${name} to ${JSON.stringify(value)} instead of its documented placeholder`);
      }
    }
  }
  for (const [id, exporter] of Object.entries(USES) as ['send-event' | 'verify', QuickstartBlock][]) {
    const text = byId.get(id);
    if (text === undefined) continue;
    const expected = [...(EXPORTS[exporter] ?? [])].sort();
    if (JSON.stringify(usedVariables(text)) !== JSON.stringify(expected)) {
      problems.push(`quickstart: ${id} reads [${usedVariables(text).join(', ')}] instead of the variables of ${exporter} [${expected.join(', ')}]`);
    }
  }
  const sendEvent = byId.get('send-event');
  if (sendEvent !== undefined) problems.push(...checkRequest(sendEvent));
  const verify = byId.get('verify');
  if (verify !== undefined && !VERIFY_COMMAND.test(verify)) {
    problems.push('quickstart: verify does not run sh verify.sh with the secret, the three headers, body.json and optionally the time to check against, then echo \'signature verified\' only when it succeeds');
  }
  return problems;
}

/** The run's values for the documented placeholders (API_BASE, API_KEY and the captured request). */
export type RunValues = Readonly<Record<keyof typeof PAGE_VALUES, string>>;

/** A value that can stand inside the page's single quotes without changing the command's words. */
const SHELL_SAFE = /^[A-Za-z0-9_.:/+=,-]+$/;

/**
 * The command text the run executes for one block: the page's text with each documented placeholder
 * of an export line replaced by the run's value, and nothing else changed. A value outside
 * SHELL_SAFE is refused, so a value can never add a word or a quote to a command.
 */
export function executedText(command: QuickstartCommand, values: Partial<RunValues>): string {
  const names = EXPORTS[command.id];
  if (names === undefined) return command.text;
  let text = command.text;
  for (const name of names.filter((entry) => entry !== 'IDEMPOTENCY_KEY')) {
    const value = values[name];
    if (value === undefined) throw new Error(`quickstart: the run has no value for ${name}`);
    if (!SHELL_SAFE.test(value)) throw new Error(`quickstart: the run's value for ${name} is not shell-safe`);
    const placeholder = `${name}='${PAGE_VALUES[name]!}'`;
    if (text.split(placeholder).length !== 2) throw new Error(`quickstart: ${command.id} does not set ${name} to its placeholder once`);
    text = text.replace(placeholder, `${name}='${value}'`);
  }
  return text;
}

/**
 * Whether an executed text is the page's text with only the placeholders replaced: the substitution
 * reversed must give the page's text back exactly (a run that edited a command cannot pass).
 */
export function isPageCommand(command: QuickstartCommand, executed: string, values: Partial<RunValues>): boolean {
  const names = EXPORTS[command.id];
  if (names === undefined) return executed === command.text;
  let text = executed;
  for (const name of names.filter((entry) => entry !== 'IDEMPOTENCY_KEY')) {
    const replaced = `${name}='${values[name] ?? ''}'`;
    if (text.split(replaced).length !== 2) return false;
    text = text.replace(replaced, `${name}='${PAGE_VALUES[name]!}'`);
  }
  return text === command.text;
}
