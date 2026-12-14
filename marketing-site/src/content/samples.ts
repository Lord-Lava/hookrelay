// Listings come from the documentation samples at MARKETING_CONTRACT_REF (plan 6.5, MW-D15), shown
// verbatim: an excerpt is a contiguous run of whole lines, never re-wrapped or edited.
import { contractFile } from './contract.ts';

export interface Token {
  kind: 'plain' | 'command' | 'flag' | 'string' | 'variable' | 'muted' | 'keyword' | 'comment' | 'key' | 'status';
  text: string;
}

export interface Excerpt {
  /** The repository path of the sample, for example docs-site/samples/curl/send-event.sh. */
  source: string;
  lines: string[];
  /** The whole excerpt as one string, for the copy button. */
  text: string;
}

/**
 * The lines of a sample from the first line that starts with `from` up to and including the first
 * later line that starts with `to` (or to the end).
 */
export function sampleExcerpt(sample: string, from: string, to?: string): Excerpt {
  const source = `docs-site/samples/${sample}`;
  const lines = contractFile(source).replace(/\n$/, '').split('\n');
  const start = lines.findIndex((line) => line.startsWith(from));
  if (start < 0) throw new Error(`sample ${sample} has no line starting with "${from}"`);
  let end = lines.length;
  if (to !== undefined) {
    const found = lines.findIndex((line, index) => index > start && line.startsWith(to));
    if (found < 0) throw new Error(`sample ${sample} has no line starting with "${to}" after "${from}"`);
    end = found + 1;
  }
  const excerpt = lines.slice(start, end);
  return { source, lines: excerpt, text: `${excerpt.join('\n')}\n` };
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

const KEYWORDS = new Set(['import', 'from', 'export', 'function', 'const', 'let', 'return', 'if', 'else', 'new', 'await',
  'def', 'package', 'func', 'public', 'static', 'final', 'class', 'private', 'throws', 'try', 'catch', 'for', 'var',
  'boolean', 'byte', 'int', 'long', 'true', 'false', 'null', 'None', 'True', 'False', 'and', 'or', 'not', 'in', 'is']);

/** A light tokenizer for JavaScript, Python, Go and Java samples: comments, strings, keywords. */
export function codeTokens(line: string): Token[] {
  const tokens: Token[] = [];
  const comment = /^(\s*)(\/\/.*|#.*|\/\*.*|\*.*|"""|''')$/.exec(line);
  if (comment && !/^\s*\*\w/.test(line)) {
    if (comment[1]) tokens.push({ kind: 'plain', text: comment[1] });
    tokens.push({ kind: 'comment', text: comment[2] ?? '' });
    return tokens;
  }
  const pattern = /(`[^`]*`|'(?:\\.|[^'\\])*'|"(?:\\.|[^"\\])*"|\/\/.*$|[A-Za-z_][\w]*|\s+|.)/g;
  for (const match of line.matchAll(pattern)) {
    const text = match[0];
    if (text.startsWith('//')) tokens.push({ kind: 'comment', text });
    else if (/^[`'"]/.test(text)) tokens.push({ kind: 'string', text });
    else if (KEYWORDS.has(text)) tokens.push({ kind: 'keyword', text });
    else tokens.push({ kind: 'plain', text });
  }
  return tokens;
}
