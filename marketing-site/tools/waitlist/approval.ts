// The approval of everything that changes or exports production's data (MW.6). Without --execute a tool
// only says what it would do: the dry run. With it, the tool prints the same dry run and then asks for a
// phrase that holds the dry run's own count, read from the terminal itself: not from standard input,
// which may hold an address, and not from the command line, which the shell's history would repeat. A plain
// pipe or a CI job has no terminal and cannot approve. A program that opens a pseudo-terminal can: this
// stops mistakes, not somebody who means it.
import { closeSync, openSync, readSync, writeSync } from 'node:fs';
import { COMMON_OPTIONS, report, ToolError } from './lib.ts';

/** The options of a tool that changes or exports data. */
export const CHANGE_OPTIONS = { ...COMMON_OPTIONS, execute: { type: 'boolean', default: false } } as const;

/**
 * The options of an erasure or a revocation, which a person can ask for while the Worker is closed or gone.
 * The flag says that this has another reason than a restore, and `withdrawal` puts that into the phrase.
 */
export const WITHDRAWAL_OPTIONS = { ...CHANGE_OPTIONS, 'worker-closed-without-restore': { type: 'boolean', default: false } } as const;

/** The action to approve; refuses the flag where nobody would be asked. */
export function withdrawal(values: { environment?: string | undefined; 'worker-closed-without-restore': boolean }, action: string): string {
  if (!values['worker-closed-without-restore']) return action;
  if (values.environment !== 'production') throw new ToolError('--worker-closed-without-restore is for production');
  return `no restore is running: ${action}`;
}

function askTerminal(prompt: string): string {
  let terminal: number;
  try {
    terminal = openSync('/dev/tty', 'r+');
  } catch {
    throw new ToolError('production needs a person at a terminal: nothing was changed or exported');
  }
  try {
    writeSync(terminal, prompt);
    const line = Buffer.alloc(256);
    return line.toString('utf8', 0, readSync(terminal, line)).replace(/\r?\n$/, '');
  } finally {
    closeSync(terminal);
  }
}

/**
 * Whether the tool may go on. Outside production always, as before. On production it prints the dry run
 * `counts`, and only with --execute and the typed phrase "<action> on production" does it return true.
 */
export function approved(values: { environment?: string | undefined; execute: boolean }, action: string, counts: Record<string, number | string>, ask: (prompt: string) => string = askTerminal): boolean {
  if (values.environment !== 'production') {
    if (values.execute) throw new ToolError('--execute is for production: elsewhere the tool acts at once, without a dry run');
    return true;
  }
  report({ dryRun: true, ...counts });
  if (!values.execute) {
    console.error('dry run: nothing was changed or exported; add --execute to go on');
    return false;
  }
  const phrase = `${action} on production`;
  if (ask(`Type "${phrase}" to go on: `) !== phrase) throw new ToolError('not confirmed: nothing was changed or exported');
  return true;
}
