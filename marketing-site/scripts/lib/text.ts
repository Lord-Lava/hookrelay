// The visible text of a built page as blocks, for the copy, forbidden-phrase and programme gates
// (independent review findings R1, R2, R4 of 2026-12-15). A block is the whole text of one element
// that is not inline (a paragraph, a list item, a heading, a button, an SVG <text> or <desc>, a
// <noscript>, the document title; <template> content too), with the text of its inline descendants joined in, so a phrase
// split across <em> or <span> elements is judged as one sentence. Every string attribute a reader
// or assistive technology meets (aria-* text, title, alt, placeholder, value, label, the strings the
// custom elements show) and every <meta> content except the technical ones is a block of its own.
// ClaimText and ProgrammeText spans inside a block are recorded with their text, so a gate can
// verify that a span shows exactly its claim or statement. <pre> and <code> are not prose: they are
// returned by codeBlocks() and checked against the contract (scripts/check-code.ts); <script> and
// <style> are skipped here and checked as files. No HTML parser dependency: the site's own markup
// is regular, and the gates run on it only.
export interface Span {
  kind: 'claim' | 'programme';
  id: string;
  text: string;
}

export interface Block {
  text: string;
  tag: string;
  spans: Span[];
}

export interface CodeBlock {
  text: string;
  /** Line texts of a <pre> (its .line children, or its text split at newlines). */
  lines: string[];
  /** Whether the lines came from .line children (then they must make up the whole text). */
  lineSpans: boolean;
  inline: boolean;
  source: string | null;
  illustrative: string | null;
  /** The id of the <pre> and its data-copy text (what a copy button puts on the clipboard). */
  id: string | null;
  copy: string | null;
}

const INLINE = new Set(['a', 'abbr', 'b', 'bdi', 'bdo', 'cite', 'data', 'dfn', 'em', 'i', 'kbd', 'mark', 'q', 's', 'samp', 'small',
  'span', 'strong', 'sub', 'sup', 'time', 'u', 'var', 'wbr', 'br', 'tspan']);
const SKIP = new Set(['script', 'style']);
const VOID = new Set(['area', 'base', 'br', 'col', 'embed', 'hr', 'img', 'input', 'link', 'meta', 'source', 'track', 'wbr']);
const TEXT_ATTRIBUTES = new Set(['title', 'alt', 'placeholder', 'label', 'data-copied', 'data-failed', 'data-label', 'data-tab-label']);
const ARIA_REFERENCES = new Set(['aria-labelledby', 'aria-describedby', 'aria-controls', 'aria-owns', 'aria-flowto', 'aria-details',
  'aria-errormessage', 'aria-activedescendant']);
const TECHNICAL_META = new Set(['charset', 'viewport', 'robots', 'color-scheme', 'referrer', 'theme-color', 'og:type', 'og:url', 'og:image',
  'og:image:width', 'og:image:height', 'twitter:card']);

const NAMED: Record<string, string> = { amp: '&', lt: '<', gt: '>', quot: '"', apos: "'", nbsp: ' ', middot: '·', mdash: '—', ndash: '–', rsquo: '’', lsquo: '‘', hellip: '…', times: '×', plusmn: '±', asymp: '≈', minus: '−' };

export function decode(text: string): string {
  return text.replace(/&(#x[0-9a-f]+|#\d+|[a-z]+);/gi, (match, code: string) => {
    if (code[0] === '#') return String.fromCodePoint(code[1]?.toLowerCase() === 'x' ? Number.parseInt(code.slice(2), 16) : Number(code.slice(1)));
    return NAMED[code.toLowerCase()] ?? match;
  });
}

export function normalise(text: string): string {
  return decode(text).replace(/\s+/g, ' ').trim();
}

function attributes(tag: string): Map<string, string> {
  const map = new Map<string, string>();
  for (const match of tag.matchAll(/\s([a-zA-Z_:][-\w:.]*)(?:\s*=\s*(?:"([^"]*)"|'([^']*)'|([^\s"'>]+)))?/g)) {
    map.set((match[1] ?? '').toLowerCase(), match[2] ?? match[3] ?? match[4] ?? '');
  }
  return map;
}

/** The attribute values of a tag that are text for a reader or assistive technology. */
function attributeBlocks(tag: string, attrs: Map<string, string>): string[] {
  const values: string[] = [];
  for (const [name, value] of attrs) {
    if (value.trim() === '') continue;
    const aria = name.startsWith('aria-') && !ARIA_REFERENCES.has(name) && !/^(?:true|false|mixed|page|step|location|date|time|polite|assertive|off|\d+)$/i.test(value);
    if (aria || TEXT_ATTRIBUTES.has(name) || (name === 'value' && tag === 'input')) values.push(value);
  }
  if (tag === 'meta') {
    const key = attrs.get('name') ?? attrs.get('property') ?? attrs.get('http-equiv') ?? '';
    if (attrs.has('content') && !TECHNICAL_META.has(key.toLowerCase()) && !attrs.has('charset')) values.push(attrs.get('content') ?? '');
  }
  return values;
}

interface Open {
  name: string;
  inline: boolean;
  block: { parts: string[]; spans: Span[] } | null;
  span: { kind: 'claim' | 'programme'; id: string; parts: string[] } | null;
  code: { parts: string[]; lines: string[]; inline: boolean; source: string | null; illustrative: string | null; id: string | null; copy: string | null } | null;
  line: string[] | null;
}

interface Parsed {
  blocks: Block[];
  code: CodeBlock[];
}

function parse(html: string): Parsed {
  const blocks: Block[] = [];
  const code: CodeBlock[] = [];
  const stack: Open[] = [];
  let skipping = 0;
  // A tag's attributes may hold ">" inside quotes (the data-copy text of a listing), so a tag ends at
  // the first ">" outside a quoted value.
  const pattern = /<!--[\s\S]*?-->|<!doctype[^>]*>|<\/?([a-zA-Z][\w-]*)((?:[^>"']|"[^"]*"|'[^']*')*)>|([^<]+)/gi;
  const nearest = <K extends 'block' | 'code' | 'line'>(key: K): Open[K] => {
    for (let index = stack.length - 1; index >= 0; index -= 1) {
      const value = stack[index]![key];
      if (value) return value;
    }
    return null as Open[K];
  };
  const close = (open: Open): void => {
    if (open.span) {
      const block = nearest('block');
      block?.spans.push({ kind: open.span.kind, id: open.span.id, text: normalise(open.span.parts.join('')) });
    }
    if (open.line) {
      const codeBlock = nearest('code');
      codeBlock?.lines.push(decode(open.line.join('')));
    }
    if (open.code) {
      const text = decode(open.code.parts.join(''));
      const lines = open.code.lines.length > 0 ? open.code.lines : text.replace(/\n$/, '').split('\n');
      code.push({ text, lines, lineSpans: open.code.lines.length > 0, inline: open.code.inline, source: open.code.source, illustrative: open.code.illustrative, id: open.code.id, copy: open.code.copy });
    }
    if (open.block) {
      const text = normalise(open.block.parts.join(''));
      if (text !== '') blocks.push({ text, tag: open.name, spans: open.block.spans });
    }
  };
  for (const match of html.matchAll(pattern)) {
    const [token, name, rest, text] = match;
    if (text !== undefined) {
      if (skipping > 0) continue;
      const inCode = nearest('code');
      if (inCode) {
        inCode.parts.push(text);
        nearest('line')?.push(text);
        continue;
      }
      nearest('block')?.parts.push(text);
      for (const open of stack) open.span?.parts.push(text);
      continue;
    }
    if (name === undefined) continue;
    const tag = name.toLowerCase();
    if (token.startsWith('</')) {
      if (SKIP.has(tag)) {
        if (skipping > 0) skipping -= 1;
        continue;
      }
      const index = stack.map((open) => open.name).lastIndexOf(tag);
      if (index < 0) continue;
      for (const open of stack.splice(index).reverse()) close(open);
      continue;
    }
    if (skipping > 0) continue;
    if (SKIP.has(tag)) {
      if (!VOID.has(tag)) skipping += 1;
      continue;
    }
    const attrs = attributes(rest ?? '');
    // Text attributes count everywhere, inside code too (review N1).
    for (const value of attributeBlocks(tag, attrs)) {
      const normalised = normalise(value);
      if (normalised !== '') blocks.push({ text: normalised, tag: `${tag}[attribute]`, spans: [] });
    }
    const selfClosing = (rest ?? '').trimEnd().endsWith('/') || VOID.has(tag);
    if (selfClosing) {
      // A line break inside a block separates words.
      if (tag === 'br') nearest('block')?.parts.push(' ');
      continue;
    }
    const insideCode = nearest('code') !== null;
    const isCode = !insideCode && (tag === 'pre' || tag === 'code');
    const claimId = attrs.get('data-claim');
    const programmeId = attrs.get('data-programme');
    const inline = INLINE.has(tag) || isCode || insideCode;
    const open: Open = {
      name: tag,
      inline,
      block: !inline ? { parts: [], spans: [] } : null,
      span: claimId !== undefined ? { kind: 'claim', id: claimId, parts: [] } : programmeId !== undefined ? { kind: 'programme', id: programmeId, parts: [] } : null,
      code: isCode ? { parts: [], lines: [], inline: tag === 'code' && !stack.some((entry) => entry.name === 'pre'), source: attrs.get('data-source') ?? null, illustrative: attrs.get('data-illustrative') ?? null, id: attrs.get('id') ?? null, copy: attrs.has('data-copy') ? decode(attrs.get('data-copy') ?? '') : null } : null,
      line: insideCode && attrs.get('class')?.split(/\s+/).includes('line') ? [] : null,
    };
    // A block's own text is separated from the text of the block that contains it.
    if (!inline) nearest('block')?.parts.push(' ');
    stack.push(open);
  }
  for (const open of stack.reverse()) close(open);
  return { blocks, code };
}

export function visibleBlocks(html: string): Block[] {
  return parse(html).blocks;
}

export function codeBlocks(html: string): CodeBlock[] {
  return parse(html).code;
}

/** Whether a piece of text is whitespace, punctuation or symbols only. */
export function isFiller(text: string): boolean {
  return /^[\s\p{P}\p{S}]*$/u.test(text);
}

/**
 * Whether `text` is a sequence of whole registered strings separated only by whitespace,
 * punctuation or symbols. A registered string must match completely, so a truncated or edited
 * sentence, or a phrase cut out of a longer one, does not pass.
 */
export function coveredByRegistry(text: string, registry: readonly string[]): boolean {
  const byFirst = new Map<string, string[]>();
  for (const entry of new Set(registry)) {
    if (entry === '') continue;
    const list = byFirst.get(entry[0]!) ?? [];
    list.push(entry);
    byFirst.set(entry[0]!, list);
  }
  const reachable = new Array<boolean>(text.length + 1).fill(false);
  reachable[0] = true;
  for (let index = 0; index < text.length; index += 1) {
    if (!reachable[index]) continue;
    const character = text[index] ?? '';
    if (/[\s\p{P}\p{S}]/u.test(character)) reachable[index + 1] = true;
    for (const entry of byFirst.get(character) ?? []) {
      if (!text.startsWith(entry, index)) continue;
      const end = index + entry.length;
      // An entry must end at a word boundary, so "A" does not cover the start of "Accept".
      if (end === text.length || !/[\p{L}\p{N}]/u.test(text[end] ?? '') || !/[\p{L}\p{N}]/u.test(entry.at(-1) ?? '')) reachable[end] = true;
    }
  }
  return reachable[text.length] === true;
}

/**
 * The text of a block with the spans that show exactly their claim removed (forbidden-list
 * exemption). A block that is, as a whole, exactly one claim (an SVG <desc> or an attribute, where
 * no span can mark it) is exempt as a whole; a claim inside longer unmarked text is not.
 */
export function withoutVerifiedClaims(block: Block, claims: ReadonlyMap<string, string>): string {
  if ([...claims.values()].some((claim) => normalise(claim) === block.text)) return '';
  let text = block.text;
  for (const span of block.spans) {
    if (span.kind === 'claim' && claims.get(span.id) === span.text) text = text.replace(span.text, ' ');
  }
  return text;
}
