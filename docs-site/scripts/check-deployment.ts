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
//     versions.json equals DIR's, and its latest artefact has the given SHA-256.
// It needs no credential and changes nothing. Exit status 1 on any problem.
import path from 'node:path';
import { parseArgs } from 'node:util';
import { brand, origins } from '../src/brand.ts';
import { headersFor, parseHeaders, parsePolicy, type HeaderRule } from './lib/headers-policy.ts';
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
const FORBIDDEN_SCRIPT_SOURCES = ["'unsafe-inline'", "'unsafe-eval'", "'strict-dynamic'", '*', 'data:', 'blob:', 'http:', 'https:'];

/** The route a file of the tree is requested at: a/index.html -> /a/, index.html -> /. */
export function requestPath(file: string): string {
  if (file === 'index.html') return '/';
  return file.endsWith('/index.html') ? `/${file.slice(0, -'index.html'.length)}` : `/${file}`;
}

/** The problems of one policy against Section 9's invariants. */
export function policyInvariantProblems(policy: string, label: string): string[] {
  const problems: string[] = [];
  const { directives, duplicates } = parsePolicy(policy);
  for (const name of duplicates) problems.push(`${label}: the policy repeats ${name}`);
  const expect = (name: string, value: string) => {
    if (JSON.stringify(directives.get(name)) !== JSON.stringify([value])) problems.push(`${label}: ${name} must be ${value}`);
  };
  expect('default-src', "'none'");
  expect('frame-ancestors', "'none'");
  expect('object-src', "'none'");
  expect('base-uri', "'none'");
  for (const source of directives.get('script-src') ?? []) {
    if (FORBIDDEN_SCRIPT_SOURCES.includes(source.toLowerCase())) problems.push(`${label}: script-src allows ${source}`);
  }
  if (!directives.has('script-src')) problems.push(`${label}: the policy has no script-src`);
  return problems;
}

/** The problems of one response's headers against the uploaded _headers rules. */
export function headerProblems(label: string, host: string, pathname: string, served: Map<string, string[]>, rules: HeaderRule[],
  noindexEverywhere: boolean): string[] {
  const problems: string[] = [];
  const expected = headersFor(rules, pathname, host);
  for (const [name, value] of expected) {
    const values = served.get(name) ?? [];
    if (values.length === 0) problems.push(`${label}: header ${name} is missing`);
    else if (values.length > 1) problems.push(`${label}: header ${name} is sent ${values.length} times`);
    else if (values[0] !== value) problems.push(`${label}: header ${name} is "${values[0]}", the uploaded _headers sets "${value}"`);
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
    .map((file) => ({ pathname: requestPath(file), expected: inputs.files.get(file)!, status: 200 }));
  if (notFound) requests.push({ pathname: MISSING_PATH, expected: notFound, status: 404 });
  const served = new Map<string, Buffer>();
  await pool(requests, inputs.concurrency ?? 8, async (request) => {
    const label = `deployment: ${origin.host}${request.pathname}`;
    let response: Fetched;
    try {
      response = await inputs.fetcher(new URL(request.pathname, origin).href);
    } catch (error) {
      problems.push(`${label}: the request failed (${(error as Error).message})`);
      return;
    }
    if (response.status !== request.status) {
      problems.push(`${label}: status ${response.status}, expected ${request.status}${response.status >= 300 && response.status < 400 ? ` (redirect to ${response.headers.get('location')?.[0] ?? '?'})` : ''}`);
      return;
    }
    if (!response.body.equals(request.expected)) {
      const scripts = (text: string) => new Set(text.match(/<script\b[^>]*>/gi) ?? []);
      const built = scripts(request.expected.toString('utf8'));
      const extra = [...scripts(response.body.toString('utf8'))].filter((tag) => !built.has(tag));
      problems.push(`${label}: the served bytes differ from the uploaded file${extra.length > 0 ? `; injected script ${extra.join(' ')}` : ''}`);
    }
    problems.push(...headerProblems(label, origin.hostname, request.pathname, response.headers, rules, noindexEverywhere));
    if (request.pathname === '/release.json' || request.pathname === '/versions.json') served.set(request.pathname, response.body);
  });
  const release = served.get('/release.json');
  if (release !== undefined) {
    const value = JSON.parse(release.toString('utf8')) as { tag?: unknown; commit?: unknown; preview?: unknown };
    if (value.tag !== inputs.tag || value.commit !== inputs.commit || value.preview !== false) {
      problems.push(`deployment: ${origin.host}/release.json names ${String(value.tag)} at ${String(value.commit)}, expected ${inputs.tag} at ${inputs.commit}`);
    }
  } else if (!inputs.files.has('release.json')) {
    problems.push('deployment: the uploaded tree has no release.json');
  }
  if (inputs.artefactSha256 !== undefined) {
    const manifest = JSON.parse(served.get('/versions.json')?.toString('utf8') ?? '{}') as { latest?: { tag?: string; artefact?: { sha256?: string } } };
    if (manifest.latest?.tag !== inputs.tag || manifest.latest?.artefact?.sha256 !== inputs.artefactSha256) {
      problems.push(`deployment: ${origin.host}/versions.json does not record ${inputs.tag}'s artefact ${inputs.artefactSha256}`);
    }
  }
  return problems.sort();
}

const REDIRECTS = [301, 302, 307, 308];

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
    if (location !== `${docsOrigin}/release.json`) throw new Error(`deployment: ${pagesUrl} redirects to ${location}, not to ${docsOrigin}/release.json`);
    redirected = true;
  } else if (pages.status !== 200) {
    throw new Error(`deployment: ${pagesUrl} answers ${pages.status}`);
  }
  try {
    await fetcher(`${docsOrigin}/release.json`);
  } catch (error) {
    if (redirected) throw error;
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

