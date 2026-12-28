// The post-deploy check (MW.5 criterion 1, SEC-2, SEC-4, SEC-18, SEC-19, SEC-21; requirement 3),
// against a fake deployment that serves a fixture tree with the headers the committed public/_headers
// gives each path (so the check's Section 14 values and the shipped file cannot drift apart), and the
// Worker's API answers. The production mode is exercised on the same fixtures (MW.5: the production
// Worker exists only from MW.6). Each violating fixture must fail.
import assert from 'node:assert/strict';
import { mkdirSync, mkdtempSync, readFileSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import path from 'node:path';
import { describe, test } from 'node:test';
import { API_HEADERS, CHECK_USER_AGENT, checkDeployment, ROBOTS_META, type Environment, type Result } from '../scripts/check-deployment.ts';
import { chrome } from '../src/content/chrome.ts';
import { listedCountryRules, parseCountryRules } from '../src/config/waitlist-countries.ts';
import { listedWaitlistEnd, parseWaitlistEnd } from '../src/config/waitlist-end.ts';
import { countryDecision, TEST_COUNTRY_HEADER } from '../worker/src/country.ts';
import { TEST_TIME_HEADER } from '../worker/src/end.ts';
import { CURRENT_FORM, CURRENT_NOTICE } from '../worker/src/legal.generated.ts';
import { POST_DEPLOY_CHECK } from '../scripts/llms-txt.ts';

const SITE_DIR = path.resolve(import.meta.dirname, '..');
const ORIGIN = 'https://marketing-preview.acct-label.workers.dev';
const PRODUCTION_ORIGIN = 'https://final-domain.dev';

/** The rules of a _headers file: [pattern, headers to set, headers to detach]. */
function rules(text: string): { pattern: string; set: [string, string][]; detach: string[] }[] {
  const out: { pattern: string; set: [string, string][]; detach: string[] }[] = [];
  for (const line of text.split('\n')) {
    if (line.startsWith('#') || line.trim() === '') continue;
    if (!line.startsWith(' ')) out.push({ pattern: line.trim(), set: [], detach: [] });
    else if (line.trim().startsWith('!')) out.at(-1)!.detach.push(line.trim().slice(1).trim().toLowerCase());
    else {
      const [name, ...value] = line.trim().split(':');
      out.at(-1)!.set.push([name!.toLowerCase(), value.join(':').trim()]);
    }
  }
  return out;
}

function headersFor(pathname: string, file: string): Headers {
  const headers = new Headers();
  for (const rule of rules(file)) {
    const pattern = new RegExp(`^${rule.pattern.replace(/[.+?^${}()|[\]\\]/g, '\\$&').replace(/\*/g, '.*')}$`);
    if (!pattern.test(pathname)) continue;
    for (const name of rule.detach) headers.delete(name);
    for (const [name, value] of rule.set) headers.append(name, value);
  }
  return headers;
}

interface Fixture {
  site: string;
  headersFile: string;
  health: string;
  /** Mutates a static response's headers. */
  tamper?: (pathname: string, headers: Headers) => void;
  submitStatus?: number;
  /** What the deployed Worker takes for the runner's country (`null`: it gets none), and whether it obeys the test header. */
  runnerCountry?: string | null;
  obeysTestCountry?: boolean;
  /** The time of the check, and whether the deployed Worker follows the end dates. */
  now?: number;
  neverEnds?: boolean;
  eventStatus?: number;
  sitekey?: string;
}

function fixtureSite(options: { sitekey?: string; meta?: boolean; llms?: string; banner?: boolean } = {}): string {
  const root = mkdtempSync(path.join(tmpdir(), 'deploy-check-'));
  const meta = options.meta === false ? '' : ROBOTS_META;
  const banner = options.banner === false ? '' : `<p class="preview-banner" role="note">${chrome.footer.previewBanner.text}</p>`;
  for (const page of ['', 'early-access/', 'faq/']) {
    mkdirSync(path.join(root, page), { recursive: true });
    const form = page === 'early-access/' ? `<waitlist-form data-sitekey="${options.sitekey ?? '1x00000000000000000000AA'}"></waitlist-form>` : '';
    writeFileSync(path.join(root, page, 'index.html'), `<!doctype html><html><head>${meta}</head><body>${banner}${form}</body></html>`);
  }
  mkdirSync(path.join(root, '_astro'));
  writeFileSync(path.join(root, '_astro', 'Base.abc123.css'), 'body{}');
  writeFileSync(path.join(root, 'robots.txt'), 'User-agent: *\nAllow: /\n');
  writeFileSync(path.join(root, '404.html'), '<!doctype html><title>404</title>');
  writeFileSync(path.join(root, '_headers'), readFileSync(path.join(SITE_DIR, 'public', '_headers'), 'utf8'));
  if (options.llms !== undefined) writeFileSync(path.join(root, 'llms.txt'), options.llms);
  return root;
}

function fakeDeployment(fixture: Fixture, origin: string): typeof fetch {
  return (async (input: string | URL | Request, init?: RequestInit) => {
    const url = new URL(String(input));
    assert.equal(url.origin, origin, 'the check requests its own origin only');
    // A descriptive User-Agent on every request (workers.dev's Browser Integrity Check, error 1010).
    assert.equal(new Headers(init?.headers).get('user-agent'), CHECK_USER_AGENT);
    const method = init?.method ?? 'GET';
    if (url.pathname.startsWith('/api/')) {
      const api = new Headers(API_HEADERS);
      if (url.pathname === '/api/v1/health') return new Response(fixture.health, { status: fixture.health.includes('"ok"') ? 200 : 503, headers: api });
      if (url.pathname === '/api/v1/provider-events' && method === 'POST') {
        const status = fixture.eventStatus ?? (origin === ORIGIN ? 404 : 401);
        return new Response('{}', { status, headers: api });
      }
      if (url.pathname === '/api/v1/waitlist' && method === 'POST') {
        const time = origin === ORIGIN ? Date.parse(new Headers(init?.headers).get(TEST_TIME_HEADER) ?? '') : fixture.now ?? BEFORE_THE_END;
        if (time >= END && fixture.neverEnds !== true) return new Response('{"code":"waitlist-closed"}', { status: 410, headers: api });
        const claimed = origin === ORIGIN && fixture.obeysTestCountry !== false ? new Headers(init?.headers).get(TEST_COUNTRY_HEADER) : null;
        const decision = countryDecision(parseCountryRules(listedCountryRules), claimed ?? (fixture.runnerCountry === undefined ? 'AQ' : fixture.runnerCountry));
        if (decision !== 'open') return new Response(`{"code":"country-${decision === 'unknown' ? 'unknown' : 'not-open'}"}`, { status: 403, headers: api });
        const body = JSON.parse(String(init?.body)) as { email?: string; challengeToken: string; noticeVersion: string; formVersion: string; ageAndCountryConfirmed: boolean };
        if (body.email === undefined) return new Response('{"code":"invalid-request"}', { status: 400, headers: api });
        assert.equal(body.ageAndCountryConfirmed, true);
        // The form's own current versions, as the served form sends them.
        assert.deepEqual([body.noticeVersion, body.formVersion], [CURRENT_NOTICE, CURRENT_FORM]);
        if (!body.email.endsWith('@example.com')) return new Response('{"code":"invalid-email"}', { status: 400, headers: api });
        return new Response('{"status":"check-your-inbox","mailDelayed":false}', { status: fixture.submitStatus ?? 202, headers: api });
      }
      return new Response('{"code":"not-found"}', { status: 404, headers: api });
    }
    let file = url.pathname.endsWith('/') ? path.join(fixture.site, url.pathname, 'index.html') : path.join(fixture.site, url.pathname);
    let status = 200;
    let body: string;
    try {
      body = readFileSync(file, 'utf8');
    } catch {
      file = path.join(fixture.site, '404.html');
      body = readFileSync(file, 'utf8');
      status = 404;
    }
    const headers = headersFor(url.pathname, fixture.headersFile);
    fixture.tamper?.(url.pathname, headers);
    return new Response(body, { status, headers });
  }) as typeof fetch;
}

const END = parseWaitlistEnd(listedWaitlistEnd)!.signUpsEnd;
const BEFORE_THE_END = END - 86_400_000;
const PREVIEW_VARS = { ENVIRONMENT: 'preview', COUNTRY_TEST_HEADER: 'on', END_TEST_HEADER: 'on', SITE_ORIGIN: ORIGIN, EMAIL_HASH_KEY_ID: 'prev-1', EMAIL_ENC_KEY_ID: 'prev-1', MANAGE_LINK_KEY_ID: 'prev-1', CAPTURE_KEY_ID: 'prev-1' };
const PRODUCTION_VARS = { ENVIRONMENT: 'production', SITE_ORIGIN: PRODUCTION_ORIGIN, EMAIL_HASH_KEY_ID: 'prod-1', EMAIL_ENC_KEY_ID: 'prod-1', MANAGE_LINK_KEY_ID: 'prod-1' };
const HEALTHY = '{"status":"ok","schemaCurrent":true,"maintenance":false}';
const HEADERS_FILE = readFileSync(path.join(SITE_DIR, 'public', '_headers'), 'utf8');

async function run(environment: Environment, fixture: Partial<Fixture> & { site: string }, vars: Record<string, string> = environment === 'preview' ? PREVIEW_VARS : PRODUCTION_VARS): Promise<Result[]> {
  const origin = environment === 'preview' ? ORIGIN : PRODUCTION_ORIGIN;
  const full: Fixture = { headersFile: HEADERS_FILE, health: HEALTHY, ...fixture };
  return checkDeployment({ environment, origin, site: fixture.site, config: { vars }, fetcher: fakeDeployment(full, origin), now: full.now ?? BEFORE_THE_END, nonce: 'abcdef012345' });
}

const failed = (results: Result[]) => results.filter((result) => result.result === 'FAIL').map((result) => result.check);
function assertFails(results: Result[], fragment: RegExp): void {
  assert.ok(failed(results).some((name) => fragment.test(name)), `expected a failure matching ${fragment}; failed: ${JSON.stringify(failed(results))}`);
}

describe('the post-deploy check, preview', () => {
  test('givenPreviewDeployment_whenChecked_thenHeadersCspNoindexAndNoCookie', async () => {
    const results = await run('preview', { site: fixtureSite() });
    assert.deepEqual(failed(results), []);
    for (const name of ['page /: 200, headers, CSP, noindex, no cookie', 'page /early-access/: 200, headers, CSP, noindex, no cookie', '/api/v1/health: 200, schemaCurrent, no maintenance (MW-D25, SEC-21)',
      'preview: an example.com submission with the Turnstile test token answers 202', 'preview: any other domain answers 400 invalid-email (the Worker runs as the preview)',
      'config: key-version ids are prev- (MW-D24)', 'config: the capture ring is configured on the preview', 'a missing page: 404 with the headers']) {
      assert.ok(results.some((result) => result.check === name && result.result === 'PASS'), name);
    }
  });

  const violations: [string, Partial<Fixture>, RegExp][] = [
    ['a Set-Cookie on a page', { tamper: (pathname, headers) => { if (pathname === '/faq/') headers.set('Set-Cookie', 'a=b'); } }, /page \/faq\//],
    ["Turnstile's origin in the homepage CSP", { tamper: (pathname, headers) => { if (pathname === '/') headers.set('Content-Security-Policy', headers.get('Content-Security-Policy')!.replace("script-src 'self'", "script-src 'self' https://challenges.cloudflare.com")); } }, /page \/:/],
    ['two CSP headers on the form route', { tamper: (pathname, headers) => { if (pathname === '/early-access/') headers.append('Content-Security-Policy', "default-src 'none'"); } }, /page \/early-access\//],
    ['no X-Robots-Tag on an asset', { tamper: (pathname, headers) => { if (pathname.startsWith('/_astro/')) headers.delete('X-Robots-Tag'); } }, /build asset/],
    ['a weaker HSTS', { tamper: (pathname, headers) => { if (pathname === '/robots.txt') headers.set('Strict-Transport-Security', 'max-age=60'); } }, /file \/robots\.txt/],
    ['a schema the Worker cannot run against', { health: '{"status":"unavailable","schemaCurrent":false,"maintenance":false}' }, /health/],
    ['maintenance mode or a restore in progress', { health: '{"status":"unavailable","schemaCurrent":true,"maintenance":true}' }, /health/],
    ['the submission refused', { submitStatus: 403 }, /example\.com submission/],
    ['a Worker that gets no country from Cloudflare', { runnerCountry: null }, /reads the country that Cloudflare reports/],
    ['a Worker without the end dates', { neverEnds: true }, /at the end of the waitlist answers 410/],
    ['a Worker that ignores the test country', { obeysTestCountry: false }, /example\.com submission/],
  ];
  for (const [name, fixture, fragment] of violations) {
    test(`givenPreviewWith_${name.replace(/\W+/g, '_')}_whenChecked_thenFails`, async () => {
      assertFails(await run('preview', { site: fixtureSite(), ...fixture }), fragment);
    });
  }

  test('givenPageWithoutTheRobotsMeta_whenChecked_thenFails', async () => {
    assertFails(await run('preview', { site: fixtureSite({ meta: false }) }), /page \//);
  });

  test('givenTheLayout_whenRead_thenItRendersTheRobotsMetaAndTheBannerTheCheckExpects', () => {
    // The check and the layout cannot drift apart (the check once expected another robots meta).
    const layout = readFileSync(path.join(SITE_DIR, 'src', 'layouts', 'Base.astro'), 'utf8');
    assert.ok(layout.includes('<meta name="robots" content="noindex, nofollow" />'), 'Base.astro renders the robots meta of ROBOTS_META');
    assert.equal(ROBOTS_META, '<meta name="robots" content="noindex, nofollow">');
    assert.ok(layout.includes('{previewBuild && <p class="preview-banner" role="note">{chrome.footer.previewBanner.text}</p>}'));
  });

  test('givenPreviewWithoutTheWorkingNameBanner_whenChecked_thenFails', async () => {
    assertFails(await run('preview', { site: fixtureSite({ banner: false }) }), /the working-name banner/);
  });

  test('givenCrossOriginGrantOnAResponse_whenChecked_thenFails', async () => {
    assertFails(await run('preview', { site: fixtureSite(), tamper: (pathname, headers) => { if (pathname === '/faq/') headers.set('Access-Control-Allow-Origin', '*'); } }), /page \/faq\//);
  });

  test('givenLlmsIndexListingAnotherOrigin_whenChecked_thenFailsWithoutARequest', async () => {
    const llms = `# Product\n\n> A summary.\n\n## Product\n\n- [Elsewhere](https://elsewhere.example/faq/): Not ours.\n`;
    // The fake deployment asserts that every request goes to the checked origin.
    assertFails(await run('preview', { site: fixtureSite({ llms }) }), /llms\.txt: \/faq\/ is on the checked origin/);
  });

  test('givenPreviewConfigWithProductionKeysOrNoCaptureRing_whenChecked_thenFails', async () => {
    assertFails(await run('preview', { site: fixtureSite() }, { ...PREVIEW_VARS, EMAIL_ENC_KEY_ID: 'prod-1' }), /key-version ids are prev-/);
    const { CAPTURE_KEY_ID: _capture, ...noCapture } = PREVIEW_VARS;
    assertFails(await run('preview', { site: fixtureSite() }, noCapture), /capture ring is configured/);
    assertFails(await run('preview', { site: fixtureSite() }, { ...PREVIEW_VARS, SITE_ORIGIN: 'https://marketing-preview.other.workers.dev' }), /SITE_ORIGIN/);
  });
});

describe('the post-deploy check, production (fixtures; the production Worker comes with MW.6)', () => {
  test('givenProductionDeploymentWithItsOwnSitekey_whenChecked_thenNoFailure', async () => {
    assert.deepEqual(failed(await run('production', { site: fixtureSite({ sitekey: '0x4AAAAAAAexampleSitekey', banner: false }) })), []);
  });

  test('givenProductionPageWithThePreviewBanner_whenChecked_thenFails', async () => {
    assertFails(await run('production', { site: fixtureSite({ sitekey: '0x4AAAAAAAexampleSitekey' }) }), /no preview banner on production/);
  });

  test('givenProductionServingATurnstileTestSitekeyOrPreviewKeyOrCaptureRing_whenChecked_thenFails', async () => {
    // MW.5 requirement 3: no Turnstile test credential and no preview key ring on production.
    assertFails(await run('production', { site: fixtureSite({ sitekey: '1x00000000000000000000AA' }) }), /no Turnstile test sitekey on production/);
    assertFails(await run('production', { site: fixtureSite({ sitekey: '0x4AAAAAAAexampleSitekey', banner: false }) }, { ...PRODUCTION_VARS, MANAGE_LINK_KEY_ID: 'prev-1' }), /key-version ids are prod-/);
    assertFails(await run('production', { site: fixtureSite({ sitekey: '0x4AAAAAAAexampleSitekey', banner: false }) }, { ...PRODUCTION_VARS, CAPTURE_KEY_ID: 'prod-1' }), /no capture ring on production/);
    assertFails(await run('production', { site: fixtureSite({ sitekey: '0x4AAAAAAAexampleSitekey', banner: false }) }, { ...PRODUCTION_VARS, TURNSTILE_SITEKEY: '1x00000000000000000000AA' }), /test credential in production vars/);
  });

  test('givenWorkerThatDoesNotRefuseAnUnsignedEvent_whenChecked_thenFails', async () => {
    const site = fixtureSite({ sitekey: '0x4AAAAAAAAAAAAAAAAAAAAA', banner: false });
    // 404 on production: the Worker runs without its mail provider. 200 anywhere: it accepts anything.
    assertFails(await run('production', { site, eventStatus: 404 }), /unsigned provider event/);
    assertFails(await run('preview', { site: fixtureSite(), eventStatus: 200 }), /unsigned provider event/);
  });

  test('givenRunnerInAnyCountry_whenEitherDeploymentIsChecked_thenNoFailure', async () => {
    const production = { site: fixtureSite({ sitekey: '0x4AAAAAAAexampleSitekey', banner: false }) };
    for (const runnerCountry of ['AQ', parseCountryRules(listedCountryRules).countries[0]!]) {
      assert.deepEqual(failed(await run('preview', { site: fixtureSite(), runnerCountry })), [], runnerCountry);
      assert.deepEqual(failed(await run('production', { ...production, runnerCountry })), [], runnerCountry);
    }
    assertFails(await run('production', { ...production, runnerCountry: null }), /reads the country that Cloudflare reports/);
  });

  test('givenTheEndOfTheWaitlist_whenProductionIsChecked_thenClosedIsExpected', async () => {
    const production = { site: fixtureSite({ sitekey: '0x4AAAAAAAexampleSitekey', banner: false }), now: END };
    assert.deepEqual(failed(await run('production', production)), []);
    assertFails(await run('production', { ...production, neverEnds: true }), /closed since the end of the waitlist/);
    // The preview goes on, whatever the day is.
    assert.deepEqual(failed(await run('preview', { site: fixtureSite(), now: END })), []);
    assertFails(await run('production', { ...production, now: BEFORE_THE_END }, { ...PRODUCTION_VARS, END_TEST_HEADER: 'on' }), /no test time on production/);
  });

  test('givenTestCountryOnProductionOrMissingOnThePreview_whenChecked_thenFails', async () => {
    const production = { site: fixtureSite({ sitekey: '0x4AAAAAAAexampleSitekey', banner: false }) };
    assertFails(await run('production', production, { ...PRODUCTION_VARS, COUNTRY_TEST_HEADER: 'on' }), /no test country on production/);
    const { COUNTRY_TEST_HEADER: _header, ...without } = PREVIEW_VARS;
    assertFails(await run('preview', { site: fixtureSite() }, without), /the preview takes a test country/);
  });

  test('givenProductionCheck_whenRun_thenNoSubmissionIsMade', async () => {
    const results = await run('production', { site: fixtureSite({ sitekey: '0x4AAAAAAAexampleSitekey', banner: false }), submitStatus: 500 });
    assert.equal(results.some((result) => /submission/.test(result.check)), false);
  });
});

describe('llms.txt and the launch tripwire (MW-Q30)', () => {
  test('givenPublishedIndexWithAMissingPage_whenChecked_thenFails', async () => {
    const llms = `# Product\n\n> A summary.\n\n## Product\n\n- [FAQ](${ORIGIN}/faq/): Answers.\n- [Gone](${ORIGIN}/gone/): Missing.\n`;
    const results = await run('preview', { site: fixtureSite({ llms }) });
    assert.ok(results.some((result) => result.check === 'llms.txt: /faq/ answers 200' && result.result === 'PASS'));
    assertFails(results, /llms\.txt: \/gone\/ answers 200/);
  });

  test('givenLlmsTripwire_whenRead_thenItNamesThisCheck', () => {
    assert.equal(POST_DEPLOY_CHECK, 'scripts/check-deployment.ts');
  });
});
