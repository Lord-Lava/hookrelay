// The post-deploy check (docs/DEVELOPER_DOCS_PLAN.md Sections 8.4 and 8.6, step DD.5).
//
// Usage (from docs-site/; docs-deploy.yml's check-preview and check-production jobs, and the
// maintainer after attaching the custom domain or a rollback):
//   node scripts/check-deployment.ts (--origin https://HOST | --preview BRANCH | --production) --site DIR
//     --tag vX.Y.Z --commit SHA [--artefact-sha256 HEX] [--concurrency 8]
// --preview checks the branch alias https://BRANCH.<project>.pages.dev of brand.ts's Pages project
// (deploy-preview uploads with --branch release-check); --production checks every origin that production serves (productionOrigins): the project's
// pages.dev host, the custom domain once it answers, and only the custom domain once pages.dev
// redirects there (D-DD27).
//
// DIR is the tree that was uploaded (the docs-dist artifact unpacked): it is the expectation. Every
// file of it is requested from the origin, without following redirects, and:
//   - an HTML route (dir/index.html as dir/) answers 200 with exactly the file's bytes, so no script
//     or anything else was injected (Cloudflare Web Analytics, email obfuscation and the like); every
//     other file answers 200 with exactly its bytes; a path that does not exist answers 404 with the
//     bytes of 404.html; nothing answers with a redirect;
//   - every response carries every header that DIR's _headers sets for its host and path, with exactly
//     that value (scripts/lib/headers-policy.ts, Cloudflare's matching rules), no second
//     Content-Security-Policy and no report-only policy;
//   - every policy keeps Section 9's invariants: default-src 'none', no 'unsafe-inline', 'unsafe-eval'
//     or 'strict-dynamic' and no wildcard or scheme source in script-src, frame-ancestors 'none',
//     object-src 'none' and base-uri 'none';
//   - every response from a pages.dev host carries X-Robots-Tag: noindex (Section 8.4), and so does
//     every response while DIR's root build is not indexable (before the launch, DD.6);
//   - the served release.json names the tag and the docs commit, and is not a preview; the served
//     versions.json equals DIR's, and its latest artefact has the given SHA-256;
//   - an llms.txt (decision MW-Q30, scripts/llms-txt.ts) is in DIR only when its root build is
//     indexable, and lists only URLs on the docs origin whose path is a page of DIR, so each listed
//     page is one of the requests above and must answer 200 with its uploaded bytes.
// It needs no credential and changes nothing. Exit status 1 on any problem.
import path from 'node:path';
import { parseArgs } from 'node:util';
import { brand, origins } from '../src/brand.ts';
import { ASSET_CACHE_CONTROL, CSP_DIRECTIVES, headersFor, PAGE_HEADERS, parseHeaders, parsePolicy, type HeaderRule } from './lib/headers-policy.ts';
import { report } from './lib/paths.ts';
import { treeEntries } from './lib/tar.ts';

/** What the check needs of a response. */
export interface Fetched {
  status: number;
  headers: Map<string, string[]>;
  body: Buffer;
}

export type Fetcher = (url: string) => Promise<Fetched>;

export interface DeploymentInputs {
  origin: string;
  /** Repository-independent: path (POSIX, relative) -> bytes of the uploaded tree. */
  files: Map<string, Buffer>;
  tag: string;
  commit: string;
  artefactSha256?: string;
  fetcher: Fetcher;
  concurrency?: number;
}

/** A path that the uploaded tree certainly does not have, for the not-found answer. */
export const MISSING_PATH = '/check-deployment-missing-page/';
/**
 * The Cache-Control that Cloudflare Pages sends on a not-found answer whatever _headers sets
 * (docs-deploy run 49562291141, five attempts): stricter than the page value, so it is accepted
 * there and nowhere else.
 */
export const NOT_FOUND_CACHE_CONTROL = 'no-store';
const HASH_SOURCE = /^'sha256-[A-Za-z0-9+/=_-]+'$/;
const REDIRECTS = [301, 302, 307, 308];

/** Served text in a problem: on one line, without control or line-separator characters (review L9). */
export function clean(text: string): string {
  return [...text].map((character) => (unsafeCharacter(character) ? '?' : character)).join('');
}

/** A C0 or C1 control character, or a Unicode line or paragraph separator. */
export function unsafeCharacter(character: string): boolean {
  const code = character.codePointAt(0)!;
  return code < 0x20 || (code >= 0x7f && code <= 0x9f) || code === 0x2028 || code === 0x2029;
}

/**
 * The route a file of the tree is requested at, as Cloudflare Pages serves it: a/index.html at a/,
 * index.html at /, x.html at x (Pages redirects x.html to x); null for 404.html, which Pages serves
 * only as the answer to a missing path (MISSING_PATH checks its bytes).
 */
export function requestPath(file: string): string | null {
  if (file === '404.html') return null;
  if (file === 'index.html') return '/';
  if (file.endsWith('/index.html')) return `/${file.slice(0, -'index.html'.length)}`;
  return file.endsWith('.html') ? `/${file.slice(0, -'.html'.length)}` : `/${file}`;
}

/**
 * The problems of one served policy against Section 9, independent of the upload (security review
 * M3): exactly the directives of CSP_DIRECTIVES, each with exactly its static sources, plus only
 * 'sha256-...' hashes in script-src and style-src.
 */
export function policyInvariantProblems(policy: string, label: string): string[] {
  const problems: string[] = [];
  const { directives, duplicates } = parsePolicy(policy);
  for (const name of duplicates) problems.push(`${label}: the policy repeats ${name}`);
  for (const [name, sources] of Object.entries(CSP_DIRECTIVES)) {
    const served = directives.get(name);
    if (served === undefined) {
      problems.push(`${label}: the policy lacks ${name}`);
      continue;
    }
    const hashed = name === 'script-src' || name === 'style-src';
    for (const source of served) {
      if (!sources.includes(source) && !(hashed && HASH_SOURCE.test(source))) problems.push(`${label}: ${name} allows ${clean(source)}`);
    }
    for (const source of sources) if (!served.includes(source)) problems.push(`${label}: ${name} lacks ${source}`);
  }
  for (const name of directives.keys()) {
    if (!(name in CSP_DIRECTIVES)) problems.push(`${label}: directive ${clean(name)} is not in the reviewed policy`);
  }
  return problems;
}

/** The comma-separated tokens of a header value, as a set (Cloudflare may add its own X-Robots-Tag). */
function tokens(value: string): string {
  return [...new Set(value.split(',').map((token) => token.trim().toLowerCase()).filter(Boolean))].sort().join(', ');
}

/**
 * The problems of one response's headers: every header that the uploaded _headers sets for this host
 * and path, with exactly that value; and, whatever the upload says, every header of Section 9 with
 * its value (Cache-Control: one of the two reviewed values) and a policy that keeps Section 9. A
 * not-found answer may instead carry NOT_FOUND_CACHE_CONTROL, which Cloudflare Pages imposes there.
 */
export function headerProblems(label: string, host: string, pathname: string, served: Map<string, string[]>, rules: HeaderRule[],
  noindexEverywhere: boolean, notFound = false): string[] {
  const problems: string[] = [];
  const expected = headersFor(rules, pathname, host);
  const required = new Map(Object.entries(PAGE_HEADERS).filter(([name]) => name !== 'Cache-Control').map(([name, value]) => [name.toLowerCase(), value]));
  for (const name of new Set([...expected.keys(), ...required.keys(), 'content-security-policy', 'cache-control'])) {
    const values = served.get(name) ?? [];
    if (notFound && name === 'cache-control' && values.length === 1 && values[0] === NOT_FOUND_CACHE_CONTROL) continue;
    const want = expected.get(name) ?? required.get(name);
    if (values.length === 0) problems.push(`${label}: header ${name} is missing`);
    else if (values.length > 1) problems.push(`${label}: header ${name} is sent ${values.length} times`);
    else if (name === 'x-robots-tag' ? want !== undefined && tokens(values[0]!) !== tokens(want) : want !== undefined && values[0] !== want) {
      problems.push(`${label}: header ${name} is "${clean(values[0]!)}", the uploaded _headers sets "${want}"`);
    }
    if (name === 'cache-control' && values.length === 1 && ![PAGE_HEADERS['Cache-Control'], ASSET_CACHE_CONTROL].includes(values[0]!)) {
      problems.push(`${label}: header cache-control is "${clean(values[0]!)}", not a reviewed value`);
    }
    if (required.has(name) && values.length === 1 && values[0] !== required.get(name) && expected.get(name) === values[0]) {
      problems.push(`${label}: header ${name} is "${clean(values[0]!)}", Section 9 requires "${required.get(name)}"`);
    }
  }
  if (served.has('content-security-policy-report-only')) problems.push(`${label}: a report-only policy is sent`);
  for (const policy of served.get('content-security-policy') ?? []) problems.push(...policyInvariantProblems(policy, label));
  const robots = (served.get('x-robots-tag') ?? []).join(', ');
  if ((host.endsWith('.pages.dev') || noindexEverywhere) && !/\bnoindex\b/.test(robots)) {
    problems.push(`${label}: X-Robots-Tag: noindex is missing${host.endsWith('.pages.dev') ? ' on a pages.dev host' : ' before the launch'}`);
  }
  return problems;
}

async function pool<T>(items: readonly T[], size: number, run: (item: T) => Promise<void>): Promise<void> {
  let next = 0;
  await Promise.all(Array.from({ length: Math.max(1, Math.min(size, items.length)) }, async () => {
    while (next < items.length) await run(items[next++]!);
  }));
}

/** The problems of the uploaded tree's llms.txt (none without one): see the header. */
export function llmsProblems(files: Map<string, Buffer>, pages: ReadonlySet<string>, noindexEverywhere: boolean): string[] {
  const index = files.get('llms.txt');
  if (index === undefined) return [];
  if (noindexEverywhere) return ['deployment: the uploaded tree has an llms.txt but its root build is not indexable'];
  const problems: string[] = [];
  for (const [, url] of index.toString('utf8').matchAll(/\]\(([^()\s]+)\)/g)) {
    if (!url!.startsWith(`${origins.docs}/`)) {
      problems.push(`deployment: llms.txt lists ${clean(url!)}, which is not on ${origins.docs}`);
    } else if (!pages.has(new URL(url!).pathname)) {
      problems.push(`deployment: llms.txt lists ${clean(url!)}, which is not a page of the uploaded tree`);
    }
  }
  return problems;
}

export async function check(inputs: DeploymentInputs): Promise<string[]> {
  const problems: string[] = [];
  const origin = new URL(inputs.origin);
  if (origin.protocol !== 'https:' || origin.pathname !== '/' || origin.search || origin.hash) {
    return [`deployment: the origin must be https://host, got ${inputs.origin}`];
  }
  const headersFile = inputs.files.get('_headers');
  if (headersFile === undefined) return ['deployment: the uploaded tree has no _headers'];
  const rules = parseHeaders(headersFile.toString('utf8'));
  const root = JSON.parse(inputs.files.get('release.json')?.toString('utf8') ?? '{}') as { indexable?: unknown };
  const noindexEverywhere = root.indexable !== true;
  const notFound = inputs.files.get('404.html');
  const requests = [...inputs.files.keys()].filter((file) => file !== '_headers').sort()
    .flatMap((file) => { const pathname = requestPath(file); return pathname === null ? [] : [{ pathname, expected: inputs.files.get(file)!, status: 200 }]; });
  problems.push(...llmsProblems(inputs.files, new Set(requests.map((request) => request.pathname)), noindexEverywhere));
  if (notFound) requests.push({ pathname: MISSING_PATH, expected: notFound, status: 404 });
  const served = new Map<string, Buffer>();
  await pool(requests, inputs.concurrency ?? 8, async (request) => {
    const label = `deployment: ${origin.host}${request.pathname}`;
    let response: Fetched;
    try {
      response = await inputs.fetcher(new URL(request.pathname, origin).href);
    } catch (error) {
      problems.push(`${label}: the request failed (${clean((error as Error).message)})`);
      return;
    }
    if (response.status !== request.status) {
      problems.push(`${label}: status ${response.status}, expected ${request.status}${response.status >= 300 && response.status < 400 ? ` (redirect to ${clean(response.headers.get('location')?.[0] ?? '?')})` : ''}`);
      return;
    }
    if (!response.body.equals(request.expected)) {
      const scripts = (text: string) => new Set(text.match(/<script\b[^>]*>/gi) ?? []);
      const built = scripts(request.expected.toString('utf8'));
      const extra = [...scripts(response.body.toString('utf8'))].filter((tag) => !built.has(tag));
      problems.push(`${label}: the served bytes differ from the uploaded file${extra.length > 0 ? `; injected script ${clean(extra.join(' '))}` : ''}`);
    }
    problems.push(...headerProblems(label, origin.hostname, request.pathname, response.headers, rules, noindexEverywhere, request.status === 404));
    if (request.pathname === '/release.json' || request.pathname === '/versions.json') served.set(request.pathname, response.body);
  });
  // A served file that is not JSON is a problem of the deployment, not a crash of the check.
  const json = (name: string): unknown => {
    try {
      return JSON.parse(served.get(name)?.toString('utf8') ?? '{}');
    } catch {
      problems.push(`deployment: ${origin.host}${name} is not JSON`);
      return {};
    }
  };
  const release = served.get('/release.json');
  if (release !== undefined) {
    const value = (json('/release.json') ?? {}) as { tag?: unknown; commit?: unknown; preview?: unknown };
    if (value.tag !== inputs.tag || value.commit !== inputs.commit || value.preview !== false) {
      problems.push(`deployment: ${origin.host}/release.json names ${clean(String(value.tag))} at ${clean(String(value.commit))}, expected ${inputs.tag} at ${inputs.commit}`);
    }
  } else if (!inputs.files.has('release.json')) {
    problems.push('deployment: the uploaded tree has no release.json');
  }
  if (inputs.artefactSha256 !== undefined) {
    const manifest = (json('/versions.json') ?? {}) as { latest?: { tag?: string; artefact?: { sha256?: string } } };
    if (manifest.latest?.tag !== inputs.tag || manifest.latest?.artefact?.sha256 !== inputs.artefactSha256) {
      problems.push(`deployment: ${origin.host}/versions.json does not record ${inputs.tag}'s artefact ${inputs.artefactSha256}`);
    }
  }
  return [...new Set(problems)].sort();
}

/** Whether a request failed because its host name does not resolve (fetch's cause, or the message). */
function unresolved(error: unknown): boolean {
  const failure = error as { code?: unknown; message?: unknown; cause?: { code?: unknown } };
  return [failure.code, failure.cause?.code].includes('ENOTFOUND') || /\bENOTFOUND\b/.test(String(failure.message ?? ''));
}

/**
 * The origins that production serves, for the check-production job (Section 8.4): the project's
 * production pages.dev host while it answers itself, or, once it answers with D-DD27's Bulk
 * Redirect, the docs host it redirects to (a redirect anywhere else is refused); and the docs host
 * as well whenever it answers at all, so the custom domain is checked from the moment the maintainer
 * attaches it. A docs host that does not resolve yet is skipped unless pages.dev redirects to it.
 */
export async function productionOrigins(pagesOrigin: string, docsOrigin: string, fetcher: Fetcher): Promise<string[]> {
  const pagesUrl = `${pagesOrigin}/release.json`;
  const pages = await fetcher(pagesUrl);
  let redirected = false;
  if (REDIRECTS.includes(pages.status)) {
    const location = pages.headers.get('location')?.[0] ?? '';
    if (location !== `${docsOrigin}/release.json`) throw new Error(`deployment: ${pagesUrl} redirects to ${clean(location)}, not to ${docsOrigin}/release.json`);
    redirected = true;
  } else if (pages.status !== 200) {
    throw new Error(`deployment: ${pagesUrl} answers ${pages.status}`);
  }
  try {
    await fetcher(`${docsOrigin}/release.json`);
  } catch (error) {
    // Only a name that does not resolve yet means "not attached"; any other failure fails (review L3).
    if (redirected || !unresolved(error)) throw error;
    return [pagesOrigin];
  }
  return redirected ? [docsOrigin] : [pagesOrigin, docsOrigin];
}

/**
 * fetch() without following redirects. Fetch joins a repeated header with ", ", so a policy header
 * that holds a second policy (", default-src ...") is split back into its policies.
 */
export const networkFetcher: Fetcher = async (url) => {
  const response = await fetch(url, { redirect: 'manual', headers: { 'accept-encoding': 'gzip, br' }, signal: AbortSignal.timeout(30_000) });
  const headers = new Map<string, string[]>();
  for (const [name, value] of response.headers) {
    headers.set(name, /^content-security-policy/.test(name) ? value.split(/,\s*(?=default-src\b)/i) : [value]);
  }
  return { status: response.status, headers, body: Buffer.from(await response.arrayBuffer()) };
};

export async function main(argv: string[] = process.argv.slice(2)): Promise<number> {
  const { values } = parseArgs({ args: argv, options: {
    origin: { type: 'string' }, preview: { type: 'string' }, production: { type: 'boolean', default: false }, site: { type: 'string' },
    tag: { type: 'string' }, commit: { type: 'string' }, 'artefact-sha256': { type: 'string' }, concurrency: { type: 'string', default: '8' },
  } });
  const targetsGiven = [values.origin !== undefined, values.preview !== undefined, values.production].filter(Boolean).length;
  if (targetsGiven !== 1 || !values.site || !values.tag || !values.commit) {
    return report('deployment', ['deployment: exactly one of --origin, --preview and --production, and --site, --tag and --commit, are required']);
  }
  if (values.preview !== undefined && !/^[a-z0-9][a-z0-9-]{0,27}$/.test(values.preview)) {
    return report('deployment', ['deployment: --preview must be a branch alias of lower-case letters, digits and hyphens']);
  }
  if (!/^v\d+\.\d+\.\d+$/.test(values.tag) || !/^[0-9a-f]{40}$/.test(values.commit)) {
    return report('deployment', ['deployment: --tag must be vX.Y.Z and --commit a full commit SHA']);
  }
  const files = new Map(treeEntries(path.resolve(values.site)).filter((entry) => entry.type === 'file')
    .map((entry) => [entry.path, entry.data!]));
  let targets: string[];
  try {
    targets = values.production ? await productionOrigins(`https://${brand.pagesProject}.pages.dev`, origins.docs, networkFetcher)
      : values.preview !== undefined ? [`https://${values.preview}.${brand.pagesProject}.pages.dev`] : [values.origin!];
  } catch (error) {
    return report('deployment', [(error as Error).message]);
  }
  const problems: string[] = [];
  for (const origin of targets) {
    problems.push(...await check({ origin, files, tag: values.tag, commit: values.commit,
      artefactSha256: values['artefact-sha256'], fetcher: networkFetcher, concurrency: Number(values.concurrency) }));
    console.log(`deployment: ${files.size} files of ${values.tag} checked on ${origin}`);
  }
  return report('deployment', problems);
}

if (import.meta.main) {
  process.exitCode = await main();
}

