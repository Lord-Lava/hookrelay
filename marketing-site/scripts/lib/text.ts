// The visible text of a built page, as fragments: every text run outside <pre>, <code>, <script>
// and <style> (SVG text and <desc> included), plus the attributes a reader or assistive technology
// meets (aria-label, title, alt, placeholder, the meta description and the strings the custom
// elements show). Attribute values and the document title are split at ": " and " | ", where the
// site joins two registered strings. A fragment remembers whether it sits inside a ProgrammeText
// (data-programme) or ClaimText (data-claim) element. No HTML parser dependency: the site's own
// markup is regular, and the checks run on it only.
export interface Fragment {
  text: string;
  programme: string | null;
  claim: boolean;
}

const SKIP = new Set(['pre', 'code', 'script', 'style']);
const VOID = new Set(['area', 'base', 'br', 'col', 'embed', 'hr', 'img', 'input', 'link', 'meta', 'source', 'track', 'wbr']);
const ATTRIBUTES = ['aria-label', 'title', 'alt', 'placeholder', 'data-copied', 'data-failed', 'data-label', 'data-tab-label'];

const NAMED: Record<string, string> = { amp: '&', lt: '<', gt: '>', quot: '"', apos: "'", nbsp: ' ', middot: '·', mdash: '—', ndash: '–', rsquo: '’', lsquo: '‘', hellip: '…', times: '×', plusmn: '±', asymp: '≈', minus: '−' };

export function decode(text: string): string {
  return text.replace(/&(#x[0-9a-f]+|#\d+|[a-z]+);/gi, (match, code: string) => {
    if (code[0] === '#') return String.fromCodePoint(code[1]?.toLowerCase() === 'x' ? Number.parseInt(code.slice(2), 16) : Number(code.slice(1)));
    return NAMED[code.toLowerCase()] ?? match;
  });
}

function normalise(text: string): string {
  return decode(text).replace(/\s+/g, ' ').trim();
}

function attributes(tag: string): Map<string, string> {
  const map = new Map<string, string>();
  for (const match of tag.matchAll(/\s([a-zA-Z_:][-\w:.]*)(?:\s*=\s*(?:"([^"]*)"|'([^']*)'|([^\s"'>]+)))?/g)) {
    map.set((match[1] ?? '').toLowerCase(), match[2] ?? match[3] ?? match[4] ?? '');
  }
  return map;
}

interface Open {
  name: string;
  programme: string | null;
  claim: boolean;
}

export function visibleFragments(html: string): Fragment[] {
  const fragments: Fragment[] = [];
  const stack: Open[] = [];
  let skipping = 0;
  const context = (): { programme: string | null; claim: boolean } => ({
    programme: [...stack].reverse().find((open) => open.programme !== null)?.programme ?? null,
    claim: stack.some((open) => open.claim),
  });
  const push = (raw: string, split: boolean): void => {
    const parts = split ? normalise(raw).split(/: | \| /) : [normalise(raw)];
    for (const part of parts) if (part !== '') fragments.push({ text: part, ...context() });
  };
  const pattern = /<!--[\s\S]*?-->|<!doctype[^>]*>|<\/?([a-zA-Z][\w-]*)([^>]*)>|([^<]+)/gi;
  let inTitle = false;
  for (const match of html.matchAll(pattern)) {
    const [token, name, rest, text] = match;
    if (text !== undefined) {
      if (skipping === 0) push(text, inTitle);
      continue;
    }
    if (name === undefined) continue;
    const tag = name.toLowerCase();
    if (token.startsWith('</')) {
      if (SKIP.has(tag) && skipping > 0) skipping -= 1;
      if (tag === 'title') inTitle = false;
      const index = stack.map((open) => open.name).lastIndexOf(tag);
      if (index >= 0) stack.splice(index);
      continue;
    }
    const attrs = attributes(rest ?? '');
    if (skipping === 0) {
      for (const attribute of ATTRIBUTES) {
        const value = attrs.get(attribute);
        if (value) push(value, true);
      }
      if (tag === 'meta' && attrs.get('name') === 'description') push(attrs.get('content') ?? '', true);
    }
    const selfClosing = (rest ?? '').trimEnd().endsWith('/') || VOID.has(tag);
    if (selfClosing) continue;
    if (SKIP.has(tag)) skipping += 1;
    if (tag === 'title') inTitle = true;
    stack.push({ name: tag, programme: attrs.get('data-programme') ?? null, claim: attrs.has('data-claim') });
  }
  return fragments;
}

/** Whether a fragment is punctuation, symbols or digits-free filler only. */
export function isFiller(text: string): boolean {
  return /^[\s\p{P}\p{S}]*$/u.test(text);
}
