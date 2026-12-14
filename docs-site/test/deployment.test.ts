// Unit tests of scripts/check-deployment.ts (Sections 8.4 and 8.6, step DD.5): the post-deploy check
// against a simulated host that serves the uploaded tree with its _headers, then breaks one rule.
import assert from 'node:assert/strict';
import { describe, test } from 'node:test';
import { check, MISSING_PATH, policyInvariantProblems, productionOrigins, requestPath, type Fetched, type Fetcher } from '../scripts/check-deployment.ts';
import { headersFor, parseHeaders } from '../scripts/lib/headers-policy.ts';

const TAG = 'v0.3.3';
const COMMIT = 'c'.repeat(40);
const POLICY = "default-src 'none'; script-src 'self' 'sha256-AAAA'; style-src 'self'; frame-ancestors 'none'; object-src 'none'; base-uri 'none'";
const HEADERS = `/*\n  Content-Security-Policy: ${POLICY}\n  X-Content-Type-Options: nosniff\n  X-Robots-Tag: noindex\n`
  + '/_astro/*\n  ! Cache-Control\n  Cache-Control: public, max-age=31536000, immutable\n'
  + 'https://docs-project.pages.dev/*\n  ! X-Robots-Tag\n  X-Robots-Tag: noindex\n'
  + 'https://:version.docs-project.pages.dev/*\n  ! X-Robots-Tag\n  X-Robots-Tag: noindex\n';

function tree(headers = HEADERS): Map<string, Buffer> {
  return new Map(Object.entries({
    _headers: headers,
    'index.html': '<!doctype html><title>Home</title><script src="/_astro/a.js"></script>',
    'api/index.html': '<!doctype html><title>API</title>',
    '404.html': '<!doctype html><title>Not found</title>',
    '_astro/a.js': 'run()',
    'release.json': JSON.stringify({ tag: TAG, commit: COMMIT, preview: false, indexable: false }),
    'versions.json': JSON.stringify({ latest: { tag: TAG, artefact: { sha256: 'f'.repeat(64) } }, versions: [] }),
  }).map(([name, text]) => [name, Buffer.from(text)]));
}

/** A host that serves `files` the way Cloudflare Pages does, then lets one change alter a response. */
function host(files: Map<string, Buffer>, change: (pathname: string, response: Fetched) => void = () => {}): Fetcher {
  const rules = parseHeaders(files.get('_headers')!.toString('utf8'));
  return async (url) => {
    const { hostname, pathname } = new URL(url);
    const file = pathname === '/' ? 'index.html' : pathname.endsWith('/') ? `${pathname.slice(1)}index.html` : pathname.slice(1);
    const body = files.get(file);
    const headers = new Map([...headersFor(rules, pathname, hostname)].map(([name, value]) => [name, [value]]));
    const response: Fetched = body === undefined || file === '_headers'
      ? { status: 404, headers, body: files.get('404.html')! } : { status: 200, headers, body };
    change(pathname, response);
    return response;
  };
}

async function run(origin: string, fetcher: Fetcher, files = tree()): Promise<string[]> {
  return check({ origin, files, tag: TAG, commit: COMMIT, artefactSha256: 'f'.repeat(64), fetcher });
}

describe('post-deploy check', () => {
  // ==================== PASSING DEPLOYMENTS ====================

  test('givenHostServingTheUploadedTree_whenChecked_thenPassesOnThePagesDevAndTheCustomDomain', async () => {
    for (const origin of ['https://docs-project.pages.dev', 'https://a1b2c3.docs-project.pages.dev', 'https://docs.example.org']) {
      assert.deepEqual(await run(origin, host(tree())), [], origin);
    }
  });

  test('givenTreeFiles_whenRequested_thenTheirRoutes', () => {
    assert.deepEqual(['index.html', 'api/index.html', '404.html', '_astro/a.js'].map(requestPath), ['/', '/api/', '/404.html', '/_astro/a.js']);
  });

  // ==================== RED-FIRST FIXTURES OF ACCEPTANCE CRITERION 4 ====================

  test('givenMissingHeader_whenChecked_thenFails', async () => {
    const problems = await run('https://docs-project.pages.dev', host(tree(), (pathname, response) => {
      if (pathname === '/api/') response.headers.delete('x-content-type-options');
    }));
    assert.deepEqual(problems, ['deployment: docs-project.pages.dev/api/: header x-content-type-options is missing']);
  });

  test('givenPolicyWithUnsafeInlineScripts_whenChecked_thenFails', async () => {
    // Given: an uploaded tree whose own _headers was weakened, served as uploaded
    const weakened = tree(HEADERS.replace("script-src 'self'", "script-src 'self' 'unsafe-inline'"));
    const problems = await run('https://docs.example.org', host(weakened), weakened);
    assert.ok(problems.length > 0 && problems.every((problem) => problem.endsWith("script-src allows 'unsafe-inline'")), problems.join('\n'));
  });

  test('givenInjectedScript_whenChecked_thenFailsNamingIt', async () => {
    const problems = await run('https://docs.example.org', host(tree(), (pathname, response) => {
      if (pathname === '/') response.body = Buffer.from(response.body.toString('utf8') + '<script src="https://static.cloudflareinsights.com/beacon.min.js"></script>');
    }));
    assert.deepEqual(problems, ['deployment: docs.example.org/: the served bytes differ from the uploaded file; '
      + 'injected script <script src="https://static.cloudflareinsights.com/beacon.min.js">']);
  });

  test('givenMissingNoindexOnPagesDev_whenChecked_thenFails', async () => {
    // Given: a build after the launch, whose _headers lost the pages.dev rules
    const launched = tree(`/*\n  Content-Security-Policy: ${POLICY}\n  X-Content-Type-Options: nosniff\n`
      + '/_astro/*\n  ! Cache-Control\n  Cache-Control: public, max-age=31536000, immutable\n');
    launched.set('release.json', Buffer.from(JSON.stringify({ tag: TAG, commit: COMMIT, preview: false, indexable: true })));
    const problems = await run('https://docs-project.pages.dev', host(launched), launched);
    assert.ok(problems.length > 0 && problems.every((problem) => problem.endsWith('X-Robots-Tag: noindex is missing on a pages.dev host')), problems.join('\n'));
    // and on the custom domain the same build may be indexed
    assert.deepEqual(await run('https://docs.example.org', host(launched), launched), []);
  });

  test('givenReleaseJsonOfAnotherTag_whenChecked_thenFails', async () => {
    const problems = await run('https://docs-project.pages.dev', host(tree(), (pathname, response) => {
      if (pathname === '/release.json') response.body = Buffer.from(JSON.stringify({ tag: 'v0.3.2', commit: COMMIT, preview: false }));
    }));
    assert.ok(problems.includes(`deployment: docs-project.pages.dev/release.json names v0.3.2 at ${COMMIT}, expected ${TAG} at ${COMMIT}`), problems.join('\n'));
  });

  // ==================== OTHER ANSWERS ====================

  test('givenRedirectSecondPolicyOrWrongNotFound_whenChecked_thenEachFails', async () => {
    const problems = await run('https://docs.example.org', host(tree(), (pathname, response) => {
      if (pathname === '/api/') Object.assign(response, { status: 301, headers: new Map([['location', ['https://elsewhere.example/']]]) });
      if (pathname === '/_astro/a.js') response.headers.set('content-security-policy', [POLICY, "default-src *"]);
      if (pathname === MISSING_PATH) response.status = 200;
    }));
    assert.deepEqual(problems, [
      'deployment: docs.example.org/_astro/a.js: header content-security-policy is sent 2 times',
      'deployment: docs.example.org/_astro/a.js: default-src must be \'none\'',
      'deployment: docs.example.org/_astro/a.js: frame-ancestors must be \'none\'',
      'deployment: docs.example.org/_astro/a.js: object-src must be \'none\'',
      'deployment: docs.example.org/_astro/a.js: base-uri must be \'none\'',
      'deployment: docs.example.org/_astro/a.js: the policy has no script-src',
      'deployment: docs.example.org/api/: status 301, expected 200 (redirect to https://elsewhere.example/)',
      `deployment: docs.example.org${MISSING_PATH}: status 200, expected 404`,
    ].sort());
  });

  test('givenPolicies_whenInvariantsChecked_thenOnlySection9PoliciesPass', () => {
    assert.deepEqual(policyInvariantProblems(POLICY, 'x'), []);
    assert.deepEqual(policyInvariantProblems(POLICY.replace("'sha256-AAAA'", "'sha256-AAAA' 'strict-dynamic' https:"), 'x'),
      ["x: script-src allows 'strict-dynamic'", 'x: script-src allows https:']);
  });

  // ==================== PRODUCTION ORIGINS (check-production) ====================

  test('givenPagesDevAndCustomDomainStates_whenProductionOriginsResolved_thenEveryServingHostAndOnlyTheDocsRedirect', async () => {
    const pages = 'https://docs-project.pages.dev';
    const docs = 'https://docs.example.org';
    const answer = (status: number, location?: string): Fetched => ({ status, body: Buffer.from('{}'),
      headers: new Map(location === undefined ? [] : [['location', [location]]]) });
    const resolve = (routes: Record<string, Fetched | Error>) => productionOrigins(pages, docs, async (url) => {
      const response = routes[url];
      if (response === undefined) throw new Error(`unexpected request ${url}`);
      if (response instanceof Error) throw response;
      return response;
    });
    const unresolved = new Error('getaddrinfo ENOTFOUND docs.example.org');

    // Then: before the custom domain exists, pages.dev only
    assert.deepEqual(await resolve({ [`${pages}/release.json`]: answer(200), [`${docs}/release.json`]: unresolved }), [pages]);
    // the custom domain attached, before the Bulk Redirect: both
    assert.deepEqual(await resolve({ [`${pages}/release.json`]: answer(200), [`${docs}/release.json`]: answer(200) }), [pages, docs]);
    // after the Bulk Redirect (D-DD27): the docs host
    assert.deepEqual(await resolve({ [`${pages}/release.json`]: answer(301, `${docs}/release.json`), [`${docs}/release.json`]: answer(200) }), [docs]);
    // a redirect anywhere else, a redirect to a host that does not answer, or an error answer: refused
    await assert.rejects(resolve({ [`${pages}/release.json`]: answer(301, 'https://elsewhere.example/release.json') }), /redirects to https:\/\/elsewhere\.example/);
    await assert.rejects(resolve({ [`${pages}/release.json`]: answer(308, `${docs}/release.json`), [`${docs}/release.json`]: unresolved }), /ENOTFOUND/);
    await assert.rejects(resolve({ [`${pages}/release.json`]: answer(404) }), /answers 404/);
  });
});
