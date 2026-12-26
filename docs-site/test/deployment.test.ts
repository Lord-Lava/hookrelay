// Unit tests of scripts/check-deployment.ts (Sections 8.4 and 8.6, step DD.5): the post-deploy check
// against a simulated host that serves the uploaded tree with its _headers the way Cloudflare Pages
// does (redirecting /x.html to /x), then breaks one rule.
import assert from 'node:assert/strict';
import { describe, test } from 'node:test';
import { check, MISSING_PATH, NOT_FOUND_CACHE_CONTROL, policyInvariantProblems, productionOrigins, requestPath, unsafeCharacter, type Fetched, type Fetcher } from '../scripts/check-deployment.ts';
import { ASSET_CACHE_CONTROL, ASSET_PATTERN, expectedPolicy, headersFor, PAGE_HEADERS, parseHeaders } from '../scripts/lib/headers-policy.ts';
import { origins } from '../src/brand.ts';

const TAG = 'v0.3.3';
const COMMIT = 'c'.repeat(40);
const POLICY = expectedPolicy(['sha256-AAAA'], ['sha256-BBBB']);
const PAGE = Object.entries(PAGE_HEADERS).map(([name, value]) => `  ${name}: ${value}\n`).join('');
const ASSETS = `${ASSET_PATTERN}\n  ! Cache-Control\n  Cache-Control: ${ASSET_CACHE_CONTROL}\n`;
const PAGES_DEV = 'https://docs-project.pages.dev/*\n  ! X-Robots-Tag\n  X-Robots-Tag: noindex\n'
  + 'https://:version.docs-project.pages.dev/*\n  ! X-Robots-Tag\n  X-Robots-Tag: noindex\n';
const HEADERS = `/*\n  Content-Security-Policy: ${POLICY}\n${PAGE}  X-Robots-Tag: noindex\n${ASSETS}${PAGES_DEV}`;

function tree(headers = HEADERS): Map<string, Buffer> {
  return new Map(Object.entries({
    _headers: headers,
    'index.html': '<!doctype html><title>Home</title><script src="/_astro/a.js"></script>',
    'other.html': '<!doctype html><title>Other</title>',
    'api/index.html': '<!doctype html><title>API</title>',
    '404.html': '<!doctype html><title>Not found</title>',
    '_astro/a.js': 'run()',
    'release.json': JSON.stringify({ tag: TAG, commit: COMMIT, preview: false, indexable: false }),
    'versions.json': JSON.stringify({ latest: { tag: TAG, artefact: { sha256: 'f'.repeat(64) } }, versions: [] }),
  }).map(([name, text]) => [name, Buffer.from(text)]));
}

/**
 * A host that serves `files` the way Cloudflare Pages does (a request for x.html or dir/index.html is
 * redirected to x or dir/, x serves x.html, and a not-found answer carries Cache-Control: no-store
 * whatever _headers sets, as docs-deploy run 49562291141 observed), then lets one change alter a
 * response.
 */
function host(files: Map<string, Buffer>, change: (pathname: string, response: Fetched) => void = () => {}): Fetcher {
  const rules = parseHeaders(files.get('_headers')!.toString('utf8'));
  return async (url) => {
    const { hostname, pathname } = new URL(url);
    const headers = new Map([...headersFor(rules, pathname, hostname)].map(([name, value]) => [name, [value]]));
    let response: Fetched;
    if (pathname.endsWith('.html')) {
      const pretty = pathname.endsWith('/index.html') ? pathname.slice(0, -'index.html'.length) : pathname.slice(0, -'.html'.length);
      response = { status: 308, headers: new Map([...headers, ['location', [pretty]]]), body: Buffer.alloc(0) };
    } else {
      const file = pathname === '/' ? 'index.html' : pathname.endsWith('/') ? `${pathname.slice(1)}index.html`
        : files.has(pathname.slice(1)) ? pathname.slice(1) : `${pathname.slice(1)}.html`;
      const body = files.get(file);
      response = body === undefined || file === '_headers' || file === '404.html'
        ? { status: 404, headers: new Map([...headers, ['cache-control', [NOT_FOUND_CACHE_CONTROL]]]), body: files.get('404.html')! }
        : { status: 200, headers, body };
    }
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

  test('givenTreeFiles_whenRequested_thenTheirPrettyRoutesAndThe404PageOnlyThroughAMissingPath', () => {
    assert.deepEqual(['index.html', 'api/index.html', '404.html', 'other.html', '_astro/a.js'].map(requestPath),
      ['/', '/api/', null, '/other', '/_astro/a.js']);
  });

  // ==================== LLMS.TXT (DECISION MW-Q30) ====================

  /** The tree of an indexable build that publishes an llms.txt listing `urls`. */
  function indexed(urls: string[], indexable = true): Map<string, Buffer> {
    const files = tree();
    files.set('release.json', Buffer.from(JSON.stringify({ tag: TAG, commit: COMMIT, preview: false, indexable })));
    files.set('llms.txt', Buffer.from(`# Docs\n\n> Summary.\n\n## Pages\n\n${urls.map((url) => `- [Page](${url}): x\n`).join('')}`));
    return files;
  }

  test('givenLlmsTxtListingPagesOfTheTree_whenChecked_thenEveryListedUrlIsRequestedAndPasses', async () => {
    // Given
    const files = indexed([`${origins.docs}/`, `${origins.docs}/api/`]);
    const requested: string[] = [];

    // When
    const problems = await run('https://docs-project.pages.dev', host(files, (pathname) => { requested.push(pathname); }), files);

    // Then
    assert.deepEqual(problems, []);
    assert.ok(['/', '/api/', '/llms.txt'].every((pathname) => requested.includes(pathname)), requested.join(' '));
  });

  test('givenLlmsTxtListingAPageOutsideTheTreeOrAnotherHost_whenChecked_thenFails', async () => {
    // Given
    const files = indexed([`${origins.docs}/gone/`, 'https://staging.example.test/api/']);

    // When
    const problems = await run('https://docs-project.pages.dev', host(files), files);

    // Then
    assert.deepEqual(problems, [
      `deployment: llms.txt lists ${origins.docs}/gone/, which is not a page of the uploaded tree`,
      `deployment: llms.txt lists https://staging.example.test/api/, which is not on ${origins.docs}`,
    ].sort());
  });

  test('givenLlmsTxtInATreeThatIsNotIndexable_whenChecked_thenFails', async () => {
    // Given
    const files = indexed([`${origins.docs}/api/`], false);

    // When
    const problems = await run('https://docs-project.pages.dev', host(files), files);

    // Then
    assert.deepEqual(problems, ['deployment: the uploaded tree has an llms.txt but its root build is not indexable']);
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

  test('givenUploadWhoseOwnHeadersDropThePolicyOrAddAScriptHost_whenChecked_thenFailsAgainstSection9', async () => {
    // Given: the upload itself is wrong, and the host serves it faithfully (security review M3)
    const noPolicy = tree(HEADERS.replace(`  Content-Security-Policy: ${POLICY}\n`, '').replace('  X-Frame-Options: DENY\n', ''));
    const foreignHost = tree(HEADERS.replace("script-src 'self'", "script-src 'self' https://cdn.example.net"));

    // Then
    const missing = await run('https://docs.example.org', host(noPolicy), noPolicy);
    assert.ok(missing.includes('deployment: docs.example.org/: header content-security-policy is missing'), missing.join('\n'));
    assert.ok(missing.includes('deployment: docs.example.org/: header x-frame-options is missing'), missing.join('\n'));
    const foreign = await run('https://docs.example.org', host(foreignHost), foreignHost);
    assert.ok(foreign.length > 0 && foreign.every((problem) => problem.endsWith('script-src allows https://cdn.example.net')), foreign.join('\n'));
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
    const launched = tree(HEADERS.replace(PAGES_DEV, '').replace('  X-Robots-Tag: noindex\n', ''));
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

  test('givenServedReleaseOrVersionsJsonThatIsNotJson_whenChecked_thenReportedAsAProblem', async () => {
    for (const name of ['/release.json', '/versions.json']) {
      // When: the host serves a body that is not JSON instead of the uploaded file
      const problems = await run('https://docs-project.pages.dev', host(tree(), (pathname, response) => {
        if (pathname === name) response.body = Buffer.from('<html>not json');
      }));

      // Then
      assert.ok(problems.includes(`deployment: docs-project.pages.dev${name} is not JSON`), `${name}: ${problems.join('\n')}`);
    }
  });

  // ==================== OTHER ANSWERS ====================

  test('givenRedirectSecondPolicyOrWrongNotFound_whenChecked_thenEachFails', async () => {
    const problems = await run('https://docs.example.org', host(tree(), (pathname, response) => {
      if (pathname === '/api/') Object.assign(response, { status: 301, headers: new Map([...response.headers, ['location', ['https://elsewhere.example/']]]) });
      if (pathname === '/_astro/a.js') response.headers.set('content-security-policy', [POLICY, "default-src *"]);
      if (pathname === MISSING_PATH) response.status = 200;
    }));
    for (const expected of [
      'deployment: docs.example.org/_astro/a.js: header content-security-policy is sent 2 times',
      'deployment: docs.example.org/_astro/a.js: default-src allows *',
      'deployment: docs.example.org/api/: status 301, expected 200 (redirect to https://elsewhere.example/)',
      `deployment: docs.example.org${MISSING_PATH}: status 200, expected 404`,
    ]) assert.ok(problems.includes(expected), `${expected}\n${problems.join('\n')}`);
  });

  test('givenNotFoundAnswerWithAnotherCacheControl_whenChecked_thenFails', async () => {
    // Given: the not-found answer is cacheable, which neither Cloudflare's no-store nor _headers allows
    const problems = await run('https://docs-project.pages.dev', host(tree(), (pathname, response) => {
      if (pathname === MISSING_PATH) response.headers.set('cache-control', ['public, max-age=3600']);
    }));

    // Then: the only problems are those of the not-found answer's Cache-Control
    assert.deepEqual(problems, [
      `deployment: docs-project.pages.dev${MISSING_PATH}: header cache-control is "public, max-age=3600", not a reviewed value`,
      `deployment: docs-project.pages.dev${MISSING_PATH}: header cache-control is "public, max-age=3600", the uploaded _headers sets "${PAGE_HEADERS['Cache-Control']}"`,
    ]);
  });

  test('givenPageAnsweringNoStore_whenChecked_thenFailsBecauseOnlyTheNotFoundAnswerMayDoSo', async () => {
    // Given: an existing page served with the not-found answer's Cache-Control
    const problems = await run('https://docs-project.pages.dev', host(tree(), (pathname, response) => {
      if (pathname === '/api/') response.headers.set('cache-control', [NOT_FOUND_CACHE_CONTROL]);
    }));

    // Then
    assert.deepEqual(problems, [
      'deployment: docs-project.pages.dev/api/: header cache-control is "no-store", not a reviewed value',
      `deployment: docs-project.pages.dev/api/: header cache-control is "no-store", the uploaded _headers sets "${PAGE_HEADERS['Cache-Control']}"`,
    ]);
  });

  test('givenNotFoundAnswerWithTheUploadedCacheControl_whenChecked_thenPasses', async () => {
    // Given: a host that, unlike Cloudflare today, applies _headers' Cache-Control to the not-found answer
    const problems = await run('https://docs-project.pages.dev', host(tree(), (pathname, response) => {
      if (pathname === MISSING_PATH) response.headers.set('cache-control', [PAGE_HEADERS['Cache-Control']!]);
    }));

    // Then
    assert.deepEqual(problems, []);
  });

  test('givenServedValuesWithLineBreaksOrControlCharacters_whenReported_thenOneLineEachWithoutThem', async () => {
    // Given: an injected tag and a header value that try to start a workflow command on a new line (review L9)
    const problems = await run('https://docs.example.org', host(tree(), (pathname, response) => {
      if (pathname === '/') response.body = Buffer.from(response.body.toString('utf8') + '<script\n::warning::x src="/y.js"></script>');
      if (pathname === '/api/') response.headers.set('referrer-policy', ['origin\r\n::error::forged']);
    }));

    // Then
    assert.ok(problems.length >= 2, problems.join('|'));
    for (const problem of problems) assert.ok(![...problem].some(unsafeCharacter), problem);
    assert.ok(['\n', '\r', '\u0007', '\u2028'].every(unsafeCharacter) && !['a', ' ', ':'].some(unsafeCharacter));
  });

  test('givenCloudflareAddingItsOwnNoindex_whenChecked_thenTheRepeatedValueStillPasses', async () => {
    // Given: a preview deployment where Cloudflare's own X-Robots-Tag joins the upload's (review L10)
    const problems = await run('https://a1b2c3.docs-project.pages.dev', host(tree(), (_pathname, response) => {
      response.headers.set('x-robots-tag', ['noindex, noindex']);
    }));
    assert.deepEqual(problems, []);
  });

  test('givenPolicies_whenInvariantsChecked_thenOnlySection9PoliciesWithHashesPass', () => {
    assert.deepEqual(policyInvariantProblems(POLICY, 'x'), []);
    assert.deepEqual(policyInvariantProblems(expectedPolicy(['sha256-Z'], []), 'x'), []);
    assert.deepEqual(policyInvariantProblems(POLICY.replace("'sha256-AAAA'", "'sha256-AAAA' 'strict-dynamic' https:"), 'x'),
      ["x: script-src allows 'strict-dynamic'", 'x: script-src allows https:']);
    assert.deepEqual(policyInvariantProblems(POLICY.replace("connect-src 'self'", "connect-src 'self' https://t.example"), 'x'),
      ['x: connect-src allows https://t.example']);
    assert.deepEqual(policyInvariantProblems(POLICY.replace("; object-src 'none'", ''), 'x'), ['x: the policy lacks object-src']);
    assert.deepEqual(policyInvariantProblems(`${POLICY}; report-uri https://r.example`, 'x'), ['x: directive report-uri is not in the reviewed policy']);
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
    await assert.rejects(resolve({ [`${pages}/release.json`]: answer(301, 'https://x.example/\n::error::forged') }),
      (error: Error) => ![...error.message].some(unsafeCharacter));
    await assert.rejects(resolve({ [`${pages}/release.json`]: answer(308, `${docs}/release.json`), [`${docs}/release.json`]: unresolved }), /ENOTFOUND/);
    await assert.rejects(resolve({ [`${pages}/release.json`]: answer(404) }), /answers 404/);
    // and once the custom domain resolves, any other failure of it is a failure, not a skip (review L3)
    await assert.rejects(resolve({ [`${pages}/release.json`]: answer(200), [`${docs}/release.json`]: new Error('certificate has expired') }),
      /certificate has expired/);
  });
});
