// The response-header policy of docs/DEVELOPER_DOCS_PLAN.md Section 9, as data: the exact source
// list of every Content-Security-Policy directive and the exact value of every other header. Used
// by scripts/csp.ts (the generated _headers must equal it), scripts/serve.ts (the local host) and
// e2e/site.spec.ts (the served headers must equal it), so a weakened policy fails all three.

/** Every directive with its static sources; script-src and style-src also get the reviewed hashes. */
export const CSP_DIRECTIVES: Readonly<Record<string, readonly string[]>> = {
  'default-src': ["'none'"],
  // 'wasm-unsafe-eval': Pagefind's WebAssembly (search returns nothing without it).
  'script-src': ["'self'", "'wasm-unsafe-eval'"],
  // 'unsafe-hashes' with the measured style-attribute hashes: the reviewed exception of ADR-039.
  'style-src': ["'self'", "'unsafe-hashes'"],
  'img-src': ["'self'", 'data:'],
  'font-src': ["'self'"],
  'connect-src': ["'self'"],
  'manifest-src': ["'self'"],
  // Explicit and narrower than the fallback (child-src, then script-src with its
  // 'wasm-unsafe-eval' and hashes): same-origin worker scripts only (Section 9, ADR-039).
  'worker-src': ["'self'"],
  'base-uri': ["'none'"],
  'form-action': ["'none'"],
  'frame-ancestors': ["'none'"],
  'object-src': ["'none'"],
  'upgrade-insecure-requests': [],
};

/** The headers of every response besides the policy (names as written in _headers). */
export const PAGE_HEADERS: Readonly<Record<string, string>> = {
  'Strict-Transport-Security': 'max-age=31536000; includeSubDomains',
  'X-Content-Type-Options': 'nosniff',
  'Referrer-Policy': 'no-referrer',
  'Permissions-Policy': 'camera=(), microphone=(), geolocation=(), payment=(), usb=()',
  'Cross-Origin-Opener-Policy': 'same-origin',
  'Cross-Origin-Resource-Policy': 'same-origin',
  'X-Frame-Options': 'DENY',
  'Cache-Control': 'public, max-age=0, must-revalidate',
};
export const PREVIEW_HEADERS: Readonly<Record<string, string>> = { 'X-Robots-Tag': 'noindex' };
export const ASSET_PATTERN = '/_astro/*';
export const ASSET_CACHE_CONTROL = 'public, max-age=31536000, immutable';

/**
 * The absolute-URL rules of the project's pages.dev hosts (Section 8.4, step DD.5): the production
 * host and every per-deployment and branch-alias host (`:version` is one DNS label), each of which
 * replaces the robots header with exactly noindex, whatever the build.
 */
export function pagesDevPatterns(project: string): string[] {
  return [`https://${project}.pages.dev/*`, `https://:version.${project}.pages.dev/*`];
}

function escapeRegExp(text: string): string {
  return text.replace(/[.+?^${}()|[\]\\]/g, '\\$&');
}

/**
 * Whether a rule's pattern matches a request, the way Cloudflare Pages documents it: a path pattern
 * (`*` matches any characters, `:name` one path segment) against the path; an absolute https pattern
 * against the host as well (`:name` one DNS label), and never without a host. Port and protocol are
 * ignored. The local server passes its own host, which no absolute pattern names.
 */
export function patternMatches(pattern: string, pathname: string, host?: string): boolean {
  let pathPattern = pattern;
  if (/^https:\/\//.test(pattern)) {
    const rest = pattern.slice('https://'.length);
    const slash = rest.indexOf('/');
    const hostPattern = slash < 0 ? rest : rest.slice(0, slash);
    pathPattern = slash < 0 ? '/' : rest.slice(slash);
    if (host === undefined) return false;
    const hostExpression = new RegExp(`^${hostPattern.split('.').map((label) => (label.startsWith(':') ? '[a-z0-9-]+' : escapeRegExp(label.toLowerCase()))).join('\\.')}$`);
    if (!hostExpression.test(host.toLowerCase().replace(/:\d+$/, ''))) return false;
  }
  const expression = new RegExp(`^${pathPattern.split('*').map((part) => part.split(/(:[A-Za-z]\w*)/)
    .map((piece) => (/^:[A-Za-z]\w*$/.test(piece) ? '[^/]+' : escapeRegExp(piece))).join('')).join('.*')}$`);
  return expression.test(pathname);
}

/** The response headers of one request (lower-case names): matching rules applied in file order. */
export function headersFor(rules: HeaderRule[], pathname: string, host?: string): Map<string, string> {
  const headers = new Map<string, string>();
  for (const rule of rules.filter((candidate) => patternMatches(candidate.pattern, pathname, host))) {
    for (const name of rule.remove) headers.delete(name);
    for (const [name, value] of rule.set) {
      const key = name.toLowerCase();
      headers.set(key, headers.has(key) ? `${headers.get(key)}, ${value}` : value);
    }
  }
  return headers;
}

export interface HeaderRule {
  pattern: string;
  set: [string, string][];
  remove: string[];
}

/** Cloudflare's _headers format: a path line, then indented "Name: value" or "! Name" lines. */
export function parseHeaders(text: string): HeaderRule[] {
  const rules: HeaderRule[] = [];
  for (const line of text.split('\n')) {
    if (line.trim() === '' || line.trimStart().startsWith('#')) continue;
    if (!line.startsWith(' ')) {
      rules.push({ pattern: line.trim(), set: [], remove: [] });
      continue;
    }
    const rule = rules.at(-1);
    if (!rule) throw new Error('_headers: a header line before the first path');
    const trimmed = line.trim();
    if (trimmed.startsWith('!')) {
      rule.remove.push(trimmed.slice(1).trim().toLowerCase());
    } else {
      const separator = trimmed.indexOf(':');
      rule.set.push([trimmed.slice(0, separator).trim(), trimmed.slice(separator + 1).trim()]);
    }
  }
  return rules;
}

/** The directives of a policy; a repeated directive is reported, not merged. */
export function parsePolicy(policy: string): { directives: Map<string, string[]>; duplicates: string[] } {
  const directives = new Map<string, string[]>();
  const duplicates: string[] = [];
  for (const part of policy.split(';').map((item) => item.trim()).filter(Boolean)) {
    const [name, ...sources] = part.split(/\s+/);
    const key = name!.toLowerCase();
    if (directives.has(key)) duplicates.push(key);
    else directives.set(key, sources);
  }
  return { directives, duplicates };
}

/** The policy string the reviewed sets produce. */
export function expectedPolicy(scriptHashes: readonly string[], styleHashes: readonly string[]): string {
  return Object.entries(CSP_DIRECTIVES).map(([name, sources]) => {
    const extra = name === 'script-src' ? scriptHashes : name === 'style-src' ? styleHashes : [];
    return [name, ...sources, ...extra.map((hash) => `'${hash}'`)].join(' ');
  }).join('; ');
}

/**
 * The differences between a policy and the Section 9 policy with exactly the reviewed hashes: every
 * directive present once, each with exactly its sources (order aside), and no other directive.
 */
export function policyProblems(policy: string, scriptHashes: readonly string[], styleHashes: readonly string[], label = 'csp'): string[] {
  const problems: string[] = [];
  const { directives, duplicates } = parsePolicy(policy);
  const { directives: expected } = parsePolicy(expectedPolicy(scriptHashes, styleHashes));
  for (const name of duplicates) problems.push(`${label}: directive ${name} is set twice`);
  for (const [name, sources] of expected) {
    const actual = directives.get(name);
    if (actual === undefined) {
      problems.push(`${label}: the policy lacks ${name}`);
      continue;
    }
    const missing = sources.filter((source) => !actual.includes(source));
    const extra = actual.filter((source) => !sources.includes(source));
    if (missing.length > 0) problems.push(`${label}: ${name} lacks ${missing.join(' ')}`);
    if (extra.length > 0) problems.push(`${label}: ${name} allows ${extra.join(' ')}, which is not in the reviewed policy`);
    if (new Set(actual).size !== actual.length) problems.push(`${label}: ${name} repeats a source`);
  }
  for (const name of directives.keys()) {
    if (!expected.has(name)) problems.push(`${label}: directive ${name} is not in the reviewed policy`);
  }
  return problems;
}

/** The exact headers every page response carries (lower-case names). */
export function expectedPageHeaders(scriptHashes: readonly string[], styleHashes: readonly string[], preview: boolean): Map<string, string> {
  const headers = new Map<string, string>([['content-security-policy', expectedPolicy(scriptHashes, styleHashes)]]);
  for (const [name, value] of Object.entries({ ...PAGE_HEADERS, ...(preview ? PREVIEW_HEADERS : {}) })) {
    headers.set(name.toLowerCase(), value);
  }
  return headers;
}

/**
 * Compares response headers (lower-case names) with the expected page headers: the policy by
 * directive, every other header by exact value. `exhaustive` also rejects headers the policy does
 * not name (for the _headers file; a served response carries the server's own headers too, but
 * never a report-only policy or a second robots header).
 */
export function headerSetProblems(actual: Map<string, string>, expected: Map<string, string>, scriptHashes: readonly string[],
  styleHashes: readonly string[], label: string, exhaustive: boolean): string[] {
  const problems: string[] = [];
  for (const [name, value] of expected) {
    const found = actual.get(name);
    if (found === undefined) {
      problems.push(`${label}: header ${name} is missing`);
    } else if (name === 'content-security-policy') {
      problems.push(...policyProblems(found, scriptHashes, styleHashes, label));
    } else if (found !== value) {
      problems.push(`${label}: header ${name} is "${found}", the policy requires "${value}"`);
    }
  }
  for (const name of actual.keys()) {
    const unexpected = exhaustive ? !expected.has(name)
      : ['content-security-policy-report-only', 'x-robots-tag'].includes(name) && !expected.has(name);
    if (unexpected) problems.push(`${label}: header ${name} is not in the reviewed policy`);
  }
  return problems;
}
