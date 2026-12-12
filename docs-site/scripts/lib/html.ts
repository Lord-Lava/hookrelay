// Markup to text for the checks that read built HTML (scripts/check-completeness.ts and
// scripts/check-claims.ts). A scanner, not a parser: it walks the markup once, removes every tag,
// comment and raw-text element (script, style), and fails on markup it cannot read, so its output
// provably holds no `<` and a malformed page is reported instead of being silently misread.
// Character references are decoded afterwards, in one pass (decodeEntities), so encoded text such as
// `&lt;` survives as code text and `&#x26;lt;` stays the literal text `&lt;`.

/** Thrown for markup the scanner cannot read: an unclosed or nested `<`, comment or raw-text element. */
export class MalformedMarkupError extends Error {
  readonly offset: number;

  constructor(message: string, offset: number) {
    super(message);
    this.name = 'MalformedMarkupError';
    this.offset = offset;
  }
}

const RAW_TEXT_ELEMENTS = new Set(['script', 'style']);
const TAG_NAME = /^\/?([A-Za-z][A-Za-z0-9-]*)/;

function malformed(html: string, offset: number, reason: string): MalformedMarkupError {
  return new MalformedMarkupError(`malformed markup at offset ${offset}: ${reason} (${JSON.stringify(html.slice(offset, offset + 40))})`, offset);
}

/**
 * The offset of the end tag of the raw-text element `name` (lower case) at or after `from`: `</`, the
 * name in any letter case and then whitespace, `/` or `>`, so `</scriptx` does not end a script.
 * Compares slices of the original text, so no offset shifts (lower-casing the whole page would: U+0130
 * becomes two code units). -1 when there is none.
 */
function rawTextEnd(html: string, name: string, from: number): number {
  for (let index = html.indexOf('</', from); index >= 0; index = html.indexOf('</', index + 2)) {
    const after = html[index + 2 + name.length];
    if (html.slice(index + 2, index + 2 + name.length).toLowerCase() === name
      && after !== undefined && ' \t\n\f\r/>'.includes(after)) return index;
  }
  return -1;
}

/** The offset just past the `>` that closes the tag opened at `open`, honouring quoted attribute values. */
function tagEnd(html: string, open: number): number {
  let quote: string | null = null;
  for (let index = open + 1; index < html.length; index += 1) {
    const character = html[index]!;
    if (quote !== null) {
      if (character === quote) quote = null;
    } else if (character === '"' || character === "'") {
      quote = character;
    } else if (character === '<') {
      throw malformed(html, open, 'a "<" inside a tag');
    } else if (character === '>') {
      return index + 1;
    }
  }
  throw malformed(html, open, 'an unclosed tag');
}

/**
 * The markup's text with every tag replaced by `replacement(tagName)` (lower case, without a slash;
 * a comment or declaration gives ''), every comment removed and every script and style element
 * removed with its content (a `/>` does not close them, as in HTML). Throws MalformedMarkupError on
 * an unclosed tag, comment or raw-text element, on a `<` inside a tag, and on a `<` that opens no
 * tag, so the result never holds a `<`.
 */
export function stripMarkup(html: string, replacement: (tagName: string) => string = () => ''): string {
  let text = '';
  let index = 0;
  while (index < html.length) {
    const open = html.indexOf('<', index);
    if (open < 0) {
      text += html.slice(index);
      break;
    }
    text += html.slice(index, open);
    if (html.startsWith('<!--', open)) {
      const close = html.indexOf('-->', open + 4);
      if (close < 0) throw malformed(html, open, 'an unclosed comment');
      index = close + 3;
      continue;
    }
    const end = tagEnd(html, open);
    if (html[open + 1] === '!' || html[open + 1] === '?') {
      index = end;
      continue;
    }
    const name = TAG_NAME.exec(html.slice(open + 1, end))?.[1]?.toLowerCase();
    if (name === undefined) throw malformed(html, open, 'a "<" that opens no tag');
    const closing = html[open + 1] === '/';
    if (!closing && RAW_TEXT_ELEMENTS.has(name)) {
      const close = rawTextEnd(html, name, end);
      if (close < 0) throw malformed(html, open, `an unclosed ${name} element`);
      index = tagEnd(html, close);
      text += replacement(name);
      continue;
    }
    text += replacement(name);
    index = end;
  }
  return text;
}

// The named references the built pages use, in the case HTML defines them; any other is left as is.
const NAMED_REFERENCES: Readonly<Record<string, string>> = {
  amp: '&', AMP: '&', lt: '<', LT: '<', gt: '>', GT: '>', quot: '"', QUOT: '"', apos: "'", nbsp: '\u00a0',
};

/**
 * Character references decoded in one pass, numeric (`&#60;`, `&#x3C;`) and named alike, so a decoded
 * `&` never starts a second reference: `&#x26;lt;` gives the text `&lt;`. A reference that names no
 * valid code point, or an unknown name, is kept as written.
 */
export function decodeEntities(text: string): string {
  return text.replace(/&(?:#[xX]([0-9a-fA-F]{1,6})|#([0-9]{1,7})|([A-Za-z][A-Za-z0-9]*));/g,
    (reference: string, hex: string | undefined, decimal: string | undefined, name: string | undefined) => {
      if (name !== undefined) return Object.hasOwn(NAMED_REFERENCES, name) ? NAMED_REFERENCES[name]! : reference;
      const codePoint = hex !== undefined ? Number.parseInt(hex, 16) : Number(decimal);
      const valid = codePoint > 0 && codePoint <= 0x10ffff && !(codePoint >= 0xd800 && codePoint <= 0xdfff);
      return valid ? String.fromCodePoint(codePoint) : reference;
    });
}
