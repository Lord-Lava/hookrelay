// What a marketing capture must never show (scripts/verify-docs-quickstart.py --screenshot-set
// marketing): the capture stops when the page's document holds a value of a real one's shape. Every
// value of the seeded data set is synthetic, so nothing is masked. Dependency-free.

const SHAPES: readonly (readonly [string, RegExp])[] = [
  ['an API key', /hr_live_[A-Za-z0-9]{12}_[A-Za-z0-9_-]{43}/g],
  ['a signing secret', /whsec_[A-Za-z0-9+/]{16,}={0,2}/g],
  ['an invitation token', /\bhri_[A-Za-z0-9_-]{16,}/g],
  ['a JSON Web Token', /\beyJ[A-Za-z0-9_-]{8,}\.eyJ[A-Za-z0-9_-]{8,}/g],
  // Four number groups; a fifth makes it a version, not an address.
  ['an IPv4 address', /(?<![\w.])(?:(?:25[0-5]|2[0-4]\d|1?\d?\d)\.){3}(?:25[0-5]|2[0-4]\d|1?\d?\d)(?!\w|\.\d)/g],
  // Eight groups, or a "::" with at least two groups, which no clock time or CSS selector has.
  ['an IPv6 address', /(?<![\w:.])(?:(?:[0-9a-f]{1,4}:){7}[0-9a-f]{1,4}|(?:[0-9a-f]{1,4}:)+(?::[0-9a-f]{1,4})+)(?![\w:])/gi],
];
const EMAIL = /[A-Za-z0-9._%+-]+@([A-Za-z0-9-]+(?:\.[A-Za-z0-9-]+)*\.[A-Za-z]{2,})/g;
/** Names nobody can own (RFC 2606 and RFC 6761). */
const RESERVED = /(?:^|\.)(?:example|test|invalid|example\.(?:com|net|org))$/i;

/** The kinds of real-shaped values in a document. They name the kind only, never the value. */
export function realShapes(text: string): string[] {
  const found = SHAPES.filter(([, pattern]) => text.search(pattern) >= 0).map(([kind]) => kind);
  if ([...text.matchAll(EMAIL)].some((match) => !RESERVED.test(match[1] ?? ''))) found.push('an email address outside the reserved names');
  return found;
}

/**
 * The page's outline without what changes on every run (identifiers, measured durations, dates and
 * counts are digits or hexadecimal), in a stable order: two captures of the same dashboard and seed have
 * the same outline, and one that differs shows that the screen changed (the drift check).
 */
export function stableOutline(snapshot: string): string {
  return snapshot.split('\n').map((line) => line.trim()
    .replace(/[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}/gi, '#')
    .replace(/\b(?=[0-9a-f]*\d)[0-9a-f]{8}\b/gi, '#')
    .replace(/\b[a-f]{8}\b/g, '#')
    .replace(/\d+(?:[.,]\d+)*/g, '#')).sort().join('\n');
}
