// The copy model (plan A.3.1, COPY-3). Every visible string of the site is an entry here or in a
// page module that uses these helpers, so scripts/check-copy.ts can prove that the built pages show
// no sentence outside the registry. Kinds:
// - fact: a product statement; `claims` lists the published claims (contract/docs-site__claims.json)
//   it rests on. A paraphrase must say no more than its claims: the independent review checks it.
// - positioning: a heading or framing line with no product fact of its own; `claims` lists the
//   claims its section proves.
// - programme: a statement about the private beta, from programme-statements.json, where every
//   entry names the maintainer decision that approved it (decision MW-Q32), never a claim.
// - site: a statement about this website itself (for example that the preview form is disabled),
//   proved by the site's own tests, or how to report a vulnerability, as SECURITY.md says.
// - interface: labels, captions and figure annotations that state no fact.
// Claims rendered verbatim through ClaimText are listed by id with `claim(id)`.
import { claimText } from './claims.ts';
import { programmeText } from './programme.ts';

export type Kind = 'fact' | 'positioning' | 'programme' | 'site' | 'interface' | 'claim';

export interface Copy {
  readonly text: string;
  readonly kind: Kind;
  readonly claims: readonly string[];
  readonly id?: string;
}

export const fact = (text: string, ...claims: string[]): Copy => ({ text, kind: 'fact', claims });
export const positioning = (text: string, ...claims: string[]): Copy => ({ text, kind: 'positioning', claims });
export const programme = (id: string): Copy => ({ text: programmeText(id), kind: 'programme', claims: [], id });
export const site = (text: string): Copy => ({ text, kind: 'site', claims: [] });
export const ui = (text: string): Copy => ({ text, kind: 'interface', claims: [] });
/** A claim rendered verbatim (ClaimText). */
export const claim = (id: string): Copy => ({ text: claimText(id), kind: 'claim', claims: [id], id });

export function isCopy(value: unknown): value is Copy {
  return typeof value === 'object' && value !== null && 'text' in value && 'kind' in value && 'claims' in value;
}

/** Every Copy entry inside a nested structure of objects and arrays. */
export function collectCopy(value: unknown, into: Copy[] = []): Copy[] {
  if (isCopy(value)) into.push(value);
  else if (Array.isArray(value)) for (const item of value) collectCopy(item, into);
  else if (typeof value === 'object' && value !== null) for (const item of Object.values(value)) collectCopy(item, into);
  return into;
}

/** The same structure with each Copy entry replaced by its text (for a script that shows registered strings). */
export type TextOf<T> = T extends Copy ? string : T extends readonly unknown[] ? { [K in keyof T]: TextOf<T[K]> } : { [K in keyof T]: TextOf<T[K]> };

export function textOf<T>(value: T): TextOf<T> {
  if (isCopy(value)) return value.text as TextOf<T>;
  if (Array.isArray(value)) return value.map((item) => textOf(item)) as unknown as TextOf<T>;
  if (typeof value === 'object' && value !== null) return Object.fromEntries(Object.entries(value).map(([key, item]) => [key, textOf(item)])) as unknown as TextOf<T>;
  return value as TextOf<T>;
}
