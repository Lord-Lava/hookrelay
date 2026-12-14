// Listings come from the documentation samples (plan 6.5, MW-D15), read at build time and shown
// verbatim: an excerpt is a contiguous run of whole lines, never re-wrapped or edited.
import { readFileSync } from 'node:fs';
import path from 'node:path';

// Resolved from the working directory (marketing-site/), because the build bundles this module.
const SAMPLES = path.resolve(process.cwd(), '../docs-site/samples');

export interface Token {
  kind: 'plain' | 'command' | 'flag' | 'string' | 'variable' | 'muted';
  text: string;
}

/** The lines of a sample from the first line that starts with `from` to the end. */
export function sampleExcerpt(file: string, from: string): string[] {
  const lines = readFileSync(path.join(SAMPLES, file), 'utf8').replace(/\n$/, '').split('\n');
  const start = lines.findIndex((line) => line.startsWith(from));
  if (start < 0) throw new Error(`sample ${file} has no line starting with "${from}"`);
  return lines.slice(start);
}

/** A small shell tokenizer for display: commands, --flags, quoted strings, $VARIABLES. */
export function shellTokens(line: string): Token[] {
  const tokens: Token[] = [];
  const pattern = /('[^']*'|"[^"]*"|--?[A-Za-z][\w-]*|\$[A-Z_]+|\\$|\s+|[^\s'"$\\]+|.)/g;
  let first = true;
  for (const match of line.matchAll(pattern)) {
    const text = match[0];
    if (/^\s+$/.test(text)) tokens.push({ kind: 'plain', text });
    else if (text === '\\') tokens.push({ kind: 'muted', text });
    else if (text.startsWith("'") || text.startsWith('"')) tokens.push({ kind: 'string', text });
    else if (text.startsWith('-')) tokens.push({ kind: 'flag', text });
    else if (text.startsWith('$')) tokens.push({ kind: 'variable', text });
    else tokens.push({ kind: first ? 'command' : 'plain', text });
    if (!/^\s+$/.test(text)) first = false;
  }
  return tokens;
}
