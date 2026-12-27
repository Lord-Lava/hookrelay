// The post-deploy check of the marketing site and its waitlist Worker (MW.5 acceptance criterion 1;
// plan 14 SEC-2, SEC-4, SEC-18, SEC-19, SEC-21; AR 11.6 steps 5 and 7), run by marketing-deploy.yml's
// check-preview and check-production jobs (no secret) against the deployed origin, with the deployed
// artefact's site/ and wrangler.<environment>.json as the expectation:
//   - every built page and file answers 200 (a missing path 404) with exactly the headers and CSP of
//     plan Section 14 (Turnstile's origin only on /early-access/), X-Robots-Tag noindex and the robots
//     meta while indexing is off (always on the preview), and no Set-Cookie on any response;
//   - GET /api/v1/health answers 200 {"status":"ok","schemaCurrent":true,"maintenance":false}: the Worker
//     accepted its configuration (prev- rings on the preview, CAPTURE_KEYS with them) and can run against
//     the applied schema (MW-D25);
//   - the configuration: ENVIRONMENT, SITE_ORIGIN, the key-version prefix (prev- or prod-), the capture
//     ring's id on the preview and its absence on production; on production no Turnstile test sitekey
//     in the served form (requirement 3);
//   - an unsigned provider event is refused: 401 on production, where a mail provider sends events, and
//     404 on the preview, which has none (SEC-20);
//   - on the preview: a submission of an example.com address with Turnstile's dummy token answers 202,
//     and any other domain 400 invalid-email (the Worker runs as the preview, decision row 370);
//   - the countries of new sign-ups: the runner's own country is unknown to us, so on the preview the check
//     names one in a header (worker/src/country.ts): a listed one is accepted, another one and an unknown one are
//     refused. One request without the header shows, on both deployments, that the Worker reads what
//     Cloudflare reports; its body is empty, so nothing is stored whatever the answer. Production has no such header;
//   - the end of the waitlist: on the preview a request that names a later time is refused as closed; on
//     production, after the end, every sign-up is, and the page says so;
//   - with --browser, in headless Chromium: zero CSP violations on every page, no request to another
//     origin than the site's and challenges.cloudflare.com (that one on /early-access/ only), and the real
//     Turnstile widget solved on /early-access/ and the form's submission accepted;
//   - when the build published llms.txt: every URL it lists answers 200 (the tripwire of
//     scripts/llms-txt.ts POST_DEPLOY_CHECK reads this import).
// It prints one JSON line per check, PASS or FAIL with a detail that names statuses and header names
// only, never a body, a token or an address; marketing-deploy.yml scans its output before printing it.
// Usage: node scripts/check-deployment.ts --environment preview|production --origin URL --site DIR --config FILE [--browser]
import { existsSync, readFileSync } from 'node:fs';
import path from 'node:path';
import { parseArgs } from 'node:util';
import { indexing } from '../src/config/site.ts';
import { chrome } from '../src/content/chrome.ts';
import { isTurnstileTestCredential } from '../worker/src/challenge.ts';
import { ISO_3166_1, listedCountryRules, parseCountryRules } from '../src/config/waitlist-countries.ts';
import { listedWaitlistEnd, parseWaitlistEnd } from '../src/config/waitlist-end.ts';
import { TEST_COUNTRY_HEADER } from '../worker/src/country.ts';
import { TEST_TIME_HEADER } from '../worker/src/end.ts';
import { CURRENT_FORM, CURRENT_NOTICE } from '../worker/src/legal.generated.ts';
import { distFiles } from './lib/dist.ts';
import { LLMS_FILE, parseIndex } from './llms-txt.ts';

export type Environment = 'preview' | 'production';

const { countries, unknownCountry } = parseCountryRules(listedCountryRules);
const LISTED = countries[0]!;
const end = parseWaitlistEnd(listedWaitlistEnd);
/** Whether `now` is after the last sign-up; the preview never closes by itself (worker/src/end.ts). */
const isClosed = (environment: Environment, now: number): boolean => environment === 'production' && end !== null && now >= end.signUpsEnd;
const NOT_LISTED = [...ISO_3166_1].find((code) => !countries.includes(code))!;

const TURNSTILE = 'https://challenges.cloudflare.com';
/** Cloudflare's dummy token, which the test sitekeys issue and only the test secret keys accept. */
export const TURNSTILE_DUMMY_TOKEN = 'XXXX.DUMMY.TOKEN.XXXX';
const PAGE_CSP = "default-src 'none'; script-src 'self'; style-src 'self'; img-src 'self' data:; font-src 'self'; connect-src 'self'; manifest-src 'self'; frame-src 'none'; worker-src 'none'; base-uri 'none'; form-action 'self'; frame-ancestors 'none'; object-src 'none'; upgrade-insecure-requests";
const FORM_CSP = PAGE_CSP.replace("script-src 'self'", `script-src 'self' ${TURNSTILE}`).replace("frame-src 'none'", `frame-src ${TURNSTILE}`);
/** The robots meta of every page while indexing is off, as src/layouts/Base.astro renders it (MW-D22). */
export const ROBOTS_META = '<meta name="robots" content="noindex, nofollow">';
/** The banner every page of the preview shows (MW-D23), and production never. */
const PREVIEW_BANNER = chrome.footer.previewBanner.text;
/** The form route: the only page whose CSP names Turnstile's origin (decision row 330). */
export const FORM_ROUTE = '/early-access/';
const NOINDEX = 'noindex, nofollow';
/**
 * The check's User-Agent: Cloudflare's Browser Integrity Check on workers.dev can refuse a default
 * library User-Agent with error 1010 before the Worker runs (developers.cloudflare.com/workers/
 * configuration/routing/workers-dev/, read 2026-12-16).
 */
export const CHECK_USER_AGENT = 'marketing-deploy-check/1 (post-deploy check)';

/** Plan Section 14's headers of every static route, exactly. */
export function staticHeaders(pathname: string, robots: boolean): Record<string, string> {
  return {
    'content-security-policy': pathname === FORM_ROUTE ? FORM_CSP : PAGE_CSP,
    'strict-transport-security': 'max-age=63072000; includeSubDomains',
    'x-content-type-options': 'nosniff',
    'referrer-policy': 'no-referrer',
    'permissions-policy': 'camera=(), microphone=(), geolocation=(), payment=(), usb=(), browsing-topics=()',
    'cross-origin-opener-policy': 'same-origin',
    'cross-origin-resource-policy': 'same-origin',
    'x-frame-options': 'DENY',
    ...(robots ? { 'x-robots-tag': NOINDEX } : {}),
  };
}

/** The API's common headers (worker/src/http.ts). */
export const API_HEADERS: Readonly<Record<string, string>> = {
  'cache-control': 'no-store',
  'x-robots-tag': NOINDEX,
  'x-content-type-options': 'nosniff',
  'content-security-policy': "default-src 'none'; frame-ancestors 'none'; base-uri 'none'",
  'referrer-policy': 'no-referrer',
  'cross-origin-resource-policy': 'same-origin',
  'x-frame-options': 'DENY',
};

export interface Result { check: string; result: 'PASS' | 'FAIL'; detail?: string }

/** The header names whose value differs from `expected` (missing included), and a Set-Cookie. */
export function headerProblems(headers: Headers, expected: Readonly<Record<string, string>>): string[] {
  const problems = Object.entries(expected).filter(([name, value]) => headers.get(name) !== value).map(([name]) => name);
  // Never a cookie, and never a cross-origin grant (the site and its API are same-origin only).
  for (const name of ['set-cookie', 'access-control-allow-origin', 'access-control-allow-credentials']) if (headers.has(name)) problems.push(name);
  return problems;
}

/** The routes of the deployed tree: every page's directory URL and every other file but the build's assets and images. */
export function routesOf(site: string): { pages: string[]; files: string[]; asset: string | null } {
  const files = distFiles(site);
  const pages = files.filter((file) => file.endsWith('/index.html')).map((file) => file.slice(0, -'index.html'.length)).sort();
  const other = files.filter((file) => !file.endsWith('.html') && !file.startsWith('/_astro/') && !file.startsWith('/fonts/') && !file.startsWith('/og/') && file !== '/_headers').sort();
  return { pages, files: other, asset: files.find((file) => file.startsWith('/_astro/') && file.endsWith('.css')) ?? null };
}

export interface CheckOptions {
  environment: Environment;
  origin: string;
  site: string;
  config: { vars: Record<string, string> };
  fetcher?: typeof fetch;
  /** The time that decides whether production is closed; the present by default. */
  now?: number;
  /** Fresh random hex for the check's own example.com address. */
  nonce?: string;
}

/** Every check but the browser's, in order. */
export async function checkDeployment(options: CheckOptions): Promise<Result[]> {
  const { environment, origin, site, config } = options;
  const fetcher = options.fetcher ?? fetch;
  const results: Result[] = [];
  const check = (name: string, ok: boolean, detail?: string) => results.push({ check: name, result: ok ? 'PASS' : 'FAIL', ...(ok || detail === undefined ? {} : { detail }) });
  const get = (pathname: string) => fetcher(new URL(pathname, origin), { redirect: 'manual', signal: AbortSignal.timeout(20_000), headers: { 'User-Agent': CHECK_USER_AGENT } });
  // The preview is never indexed; production only once indexing.marketing is on (MW-D22).
  const robots = environment === 'preview' || !indexing.marketing;

  // The configuration the artefact deployed (the Worker's health below proves it accepted it).
  const vars = config.vars;
  check('config: ENVIRONMENT', vars.ENVIRONMENT === environment, `ENVIRONMENT is not ${environment}`);
  check('config: SITE_ORIGIN is the checked origin', vars.SITE_ORIGIN === origin);
  const prefix = environment === 'preview' ? 'prev-' : 'prod-';
  const ids = ['EMAIL_HASH_KEY_ID', 'EMAIL_ENC_KEY_ID', 'MANAGE_LINK_KEY_ID', 'CAPTURE_KEY_ID'].filter((name) => vars[name] !== undefined);
  check(`config: key-version ids are ${prefix} (MW-D24)`, ids.length >= 3 && ids.every((name) => vars[name]!.startsWith(prefix)));
  check(environment === 'preview' ? 'config: the capture ring is configured on the preview' : 'config: no capture ring on production',
    environment === 'preview' ? vars.CAPTURE_KEY_ID !== undefined : vars.CAPTURE_KEY_ID === undefined);
  check(environment === 'preview' ? 'config: the preview takes a test country' : 'config: no test country on production', vars.COUNTRY_TEST_HEADER === (environment === 'preview' ? 'on' : undefined));
  check(environment === 'preview' ? 'config: the preview takes a test time' : 'config: no test time on production', vars.END_TEST_HEADER === (environment === 'preview' ? 'on' : undefined));
  check('config: no Turnstile test credential in production vars', environment === 'preview' || !Object.values(vars).some((value) => isTurnstileTestCredential(value)));

  const { pages, files, asset } = routesOf(site);
  for (const page of pages) {
    const response = await get(page);
    const body = await response.text();
    const problems = headerProblems(response.headers, { ...staticHeaders(page, robots), 'cache-control': 'no-cache' });
    const meta = body.includes(ROBOTS_META);
    check(`page ${page}: 200, headers, CSP, noindex, no cookie`, response.status === 200 && problems.length === 0 && meta === robots,
      `status ${response.status}; headers ${problems.join(',') || 'ok'}; robots meta ${meta}`);
    const banner = body.includes(PREVIEW_BANNER);
    check(environment === 'preview' ? `page ${page}: the working-name banner (MW-D23)` : `page ${page}: no preview banner on production`, banner === (environment === 'preview'));
    if (page === FORM_ROUTE) {
      const sitekey = /data-sitekey="([^"]*)"/.exec(body)?.[1] ?? '';
      check('form: a sitekey is served', sitekey !== '');
      check(environment === 'preview' ? 'form: the preview may run a Turnstile test sitekey' : 'form: no Turnstile test sitekey on production',
        environment === 'preview' || !isTurnstileTestCredential(sitekey));
    }
  }
  for (const file of files) {
    const response = await get(file);
    await response.arrayBuffer();
    const problems = headerProblems(response.headers, staticHeaders(file, robots));
    check(`file ${file}: 200, headers, noindex, no cookie`, response.status === 200 && problems.length === 0, `status ${response.status}; headers ${problems.join(',') || 'ok'}`);
  }
  if (asset !== null) {
    const response = await get(asset);
    await response.arrayBuffer();
    const problems = headerProblems(response.headers, { ...staticHeaders(asset, robots), 'cache-control': 'public, max-age=31536000, immutable' });
    check('a hashed build asset: 200, immutable, headers', response.status === 200 && problems.length === 0, `status ${response.status}; headers ${problems.join(',') || 'ok'}`);
  }
  const missing = await get('/deploy-check-missing-page/');
  await missing.arrayBuffer();
  const missingProblems = headerProblems(missing.headers, staticHeaders('/deploy-check-missing-page/', robots));
  check('a missing page: 404 with the headers', missing.status === 404 && missingProblems.length === 0, `status ${missing.status}; headers ${missingProblems.join(',') || 'ok'}`);

  const health = await get('/api/v1/health');
  const healthBody = await health.text();
  const healthProblems = headerProblems(health.headers, API_HEADERS);
  check('/api/v1/health: 200, schemaCurrent, no maintenance (MW-D25, SEC-21)', health.status === 200 && healthBody === '{"status":"ok","schemaCurrent":true,"maintenance":false}' && healthProblems.length === 0,
    `status ${health.status}; schemaCurrent ${/"schemaCurrent":true/.test(healthBody)}; maintenance ${/"maintenance":true/.test(healthBody)}; headers ${healthProblems.join(',') || 'ok'}`);
  const unknown = await fetcher(new URL('/api/v1/deploy-check', origin), { method: 'POST', redirect: 'manual', body: '{}', headers: { 'Content-Type': 'application/json', Origin: origin, 'User-Agent': CHECK_USER_AGENT } });
  await unknown.arrayBuffer();
  check('an unknown API path: 404 with the API headers, no cookie', unknown.status === 404 && headerProblems(unknown.headers, API_HEADERS).length === 0, `status ${unknown.status}`);

  const event = await fetcher(new URL('/api/v1/provider-events', origin), { method: 'POST', redirect: 'manual', body: '{}', headers: { 'Content-Type': 'application/json', 'User-Agent': CHECK_USER_AGENT } });
  await event.arrayBuffer();
  check(environment === 'preview' ? 'an unsigned provider event: 404, the preview has no mail provider' : 'an unsigned provider event: 401 (SEC-20)',
    event.status === (environment === 'preview' ? 404 : 401) && headerProblems(event.headers, API_HEADERS).length === 0, `status ${event.status}`);

  const country = await fetcher(new URL('/api/v1/waitlist', origin), { method: 'POST', redirect: 'manual', body: '{}', headers: { 'Content-Type': 'application/json', Origin: origin, 'User-Agent': CHECK_USER_AGENT } });
  const countryBody = await country.text();
  if (isClosed(environment, options.now ?? Date.now())) {
    check('sign-ups: closed since the end of the waitlist (410 waitlist-closed)', country.status === 410 && /"code":"waitlist-closed"/.test(countryBody), `status ${country.status}`);
  } else {
    // The runner's country is on the list (the empty body is refused) or it is not. Never "unknown": that would
    // mean that the Worker does not get what Cloudflare reports, and would refuse everybody.
    check('sign-ups: the Worker reads the country that Cloudflare reports', (country.status === 400 && /"code":"invalid-request"/.test(countryBody)) || (country.status === 403 && /"code":"country-not-open"/.test(countryBody)),
      `status ${country.status}`);
  }

  if (environment === 'preview') {
    const submit = (email: string, claimed = LISTED) => fetcher(new URL('/api/v1/waitlist', origin), {
      method: 'POST', redirect: 'manual',
      headers: { 'Content-Type': 'application/json', Origin: origin, 'Sec-Fetch-Site': 'same-origin', 'Idempotency-Key': crypto.randomUUID(), 'User-Agent': CHECK_USER_AGENT, [TEST_COUNTRY_HEADER]: claimed },
      body: JSON.stringify({ email, challengeToken: TURNSTILE_DUMMY_TOKEN, noticeVersion: CURRENT_NOTICE, formVersion: CURRENT_FORM, ageAndCountryConfirmed: true }),
    });
    const nonce = options.nonce ?? Array.from(crypto.getRandomValues(new Uint8Array(6)), (byte) => byte.toString(16).padStart(2, '0')).join('');
    const accepted = await submit(`deploy-check-${nonce}@example.com`);
    const acceptedBody = await accepted.text();
    check('preview: an example.com submission with the Turnstile test token answers 202', accepted.status === 202 && /^\{"status":"check-your-inbox"/.test(acceptedBody)
      && headerProblems(accepted.headers, API_HEADERS).length === 0, `status ${accepted.status}`);
    const refused = await submit(`deploy-check-${nonce}@example.org`);
    const refusedBody = await refused.text();
    check('preview: any other domain answers 400 invalid-email (the Worker runs as the preview)', refused.status === 400 && /"code":"invalid-email"/.test(refusedBody), `status ${refused.status}`);
    const abroad = await submit(`deploy-check-${nonce}@example.com`, NOT_LISTED);
    const abroadBody = await abroad.text();
    check('preview: a sign-up from a country that is not on the list answers 403 country-not-open', abroad.status === 403 && /"code":"country-not-open"/.test(abroadBody)
      && headerProblems(abroad.headers, API_HEADERS).length === 0, `status ${abroad.status}`);
    const unknown = await submit(`deploy-check-${nonce}@example.com`, 'XX');
    const unknownBody = await unknown.text();
    check(`preview: a sign-up from an unknown country is ${unknownCountry === 'refuse' ? 'refused (403 country-unknown)' : 'accepted'}`,
      unknownCountry === 'refuse' ? unknown.status === 403 && /"code":"country-unknown"/.test(unknownBody) : unknown.status === 202, `status ${unknown.status}`);
  }

  if (environment === 'preview' && end !== null) {
    const late = await fetcher(new URL('/api/v1/waitlist', origin), { method: 'POST', redirect: 'manual', body: '{}', headers: {
      'Content-Type': 'application/json', Origin: origin, 'User-Agent': CHECK_USER_AGENT, [TEST_COUNTRY_HEADER]: LISTED, [TEST_TIME_HEADER]: new Date(end.signUpsEnd).toISOString(),
    } });
    const lateBody = await late.text();
    check('preview: a sign-up at the end of the waitlist answers 410 waitlist-closed', late.status === 410 && /"code":"waitlist-closed"/.test(lateBody), `status ${late.status}`);
  }

  const llms = path.join(site, LLMS_FILE);
  if (existsSync(llms)) {
    const { index, problems } = parseIndex(readFileSync(llms, 'utf8'));
    check('llms.txt: the published index parses', problems.length === 0, `${problems.length} problem(s)`);
    for (const url of index.sections.flatMap((section) => section.entries.map((entry) => entry.url))) {
      // Only URLs of the checked origin are requested; any other fails without a request.
      if (new URL(url).origin !== origin) {
        check(`llms.txt: ${new URL(url).pathname} is on the checked origin`, false, 'another origin');
        continue;
      }
      const response = await fetcher(url, { redirect: 'manual', signal: AbortSignal.timeout(20_000), headers: { 'User-Agent': CHECK_USER_AGENT } });
      await response.arrayBuffer();
      check(`llms.txt: ${new URL(url).pathname} answers 200`, response.status === 200, `status ${response.status}`);
    }
  }
  return results;
}

/** The browser checks (SEC-2, SEC-3): headless Chromium of the pinned Playwright image, real Turnstile. */
export async function checkInBrowser(environment: Environment, origin: string, pages: readonly string[], nonce: string): Promise<Result[]> {
  const { chromium } = await import('playwright-core');
  const results: Result[] = [];
  const check = (name: string, ok: boolean, detail?: string) => results.push({ check: name, result: ok ? 'PASS' : 'FAIL', ...(ok || detail === undefined ? {} : { detail }) });
  const browser = await chromium.launch();
  try {
    for (const page of pages) {
      const context = await browser.newContext({ serviceWorkers: 'block' });
      const tab = await context.newPage();
      await tab.addInitScript(() => {
        (window as unknown as { __csp: string[] }).__csp = [];
        document.addEventListener('securitypolicyviolation', (event) => (window as unknown as { __csp: string[] }).__csp.push(event.violatedDirective));
      });
      const foreign: string[] = [];
      tab.on('request', (request) => {
        const requested = new URL(request.url());
        if (requested.origin !== origin && !(requested.origin === TURNSTILE && page === FORM_ROUTE)) foreign.push(requested.origin);
      });
      await tab.goto(new URL(page, origin).toString(), { waitUntil: 'load', timeout: 30_000 });
      if (page === FORM_ROUTE && isClosed(environment, Date.now())) {
        check('browser: the page says that the waitlist is closed', await tab.locator('[data-closed]').isVisible() && !(await tab.locator('#email').isVisible()));
      } else if (page === FORM_ROUTE) {
        await tab.locator('#email').focus();
        // The preview's test sitekey always solves; production's real widget may challenge a headless
        // browser on a runner, so there it must load (its frame appears), not solve.
        let ready = true;
        try {
          await tab.locator(environment === 'preview' ? 'waitlist-form[data-ready]' : `iframe[src^="${TURNSTILE}/"]`).first().waitFor({ state: 'attached', timeout: 30_000 });
        } catch {
          ready = false;
        }
        check(environment === 'preview' ? 'browser: the real Turnstile widget loads and solves on /early-access/' : 'browser: the real Turnstile widget loads on /early-access/', ready);
        if (ready && environment === 'preview') {
          let status = 0;
          try {
            // The runner's own country may not be on the list: the form's request goes out with a listed one.
            await tab.route(new URL('/api/v1/waitlist', origin).toString(), (route) => route.continue({ headers: { ...route.request().headers(), [TEST_COUNTRY_HEADER.toLowerCase()]: LISTED } }));
            await tab.locator('#email').fill(`deploy-check-${nonce}@example.com`);
            await tab.locator('#statement').check();
            const answer = tab.waitForResponse((response) => response.url() === new URL('/api/v1/waitlist', origin).toString(), { timeout: 30_000 });
            await tab.locator('waitlist-form button[type="submit"]').click();
            status = (await answer).status();
          } catch {
            status = 0;
          }
          check('browser: the form submission with the solved widget answers 202', status === 202, `status ${status}`);
        }
      }
      await tab.waitForTimeout(500);
      const violations = await tab.evaluate(() => (window as unknown as { __csp: string[] }).__csp);
      check(`browser ${page}: zero CSP violations`, violations.length === 0, `directives ${[...new Set(violations)].join(',')}`);
      check(`browser ${page}: no foreign request`, foreign.length === 0, `origins ${[...new Set(foreign)].join(',')}`);
      await context.close();
    }
  } finally {
    await browser.close();
  }
  return results;
}

if (import.meta.main) {
  const { values } = parseArgs({ options: { environment: { type: 'string' }, origin: { type: 'string' }, site: { type: 'string' }, config: { type: 'string' }, browser: { type: 'boolean', default: false } } });
  const environment = values.environment;
  if ((environment !== 'preview' && environment !== 'production') || values.origin === undefined || values.site === undefined || values.config === undefined) {
    console.error('check-deployment: usage: --environment preview|production --origin URL --site DIR --config FILE [--browser]');
    process.exit(2);
  }
  const origin = new URL(values.origin).origin;
  const config = JSON.parse(readFileSync(values.config, 'utf8')) as { vars: Record<string, string> };
  const nonce = Array.from(crypto.getRandomValues(new Uint8Array(6)), (byte) => byte.toString(16).padStart(2, '0')).join('');
  let results: Result[];
  try {
    results = await checkDeployment({ environment, origin, site: values.site, config, nonce });
    if (values.browser) results.push(...await checkInBrowser(environment, origin, routesOf(values.site).pages, nonce));
  } catch (error) {
    results = [{ check: 'the check ran to the end', result: 'FAIL', detail: error instanceof Error ? error.name : 'error' }];
  }
  for (const result of results) console.log(JSON.stringify(result));
  const failed = results.filter((result) => result.result === 'FAIL').length;
  console.log(JSON.stringify({ environment, checks: results.length, failed }));
  process.exitCode = failed === 0 ? 0 : 1;
}
