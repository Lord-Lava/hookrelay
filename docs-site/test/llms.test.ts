// Unit tests of scripts/llms-txt.ts, the llms.txt index of the documentation (decision MW-Q30):
// generated at build time from the public page manifest, written only into an indexable build, and
// refused by the gate when it lists anything but a built, published page of the site.
import assert from 'node:assert/strict';
import { existsSync, mkdirSync, readFileSync, rmSync, writeFileSync } from 'node:fs';
import path from 'node:path';
import { describe, test } from 'node:test';
import { wireContract } from '../src/brand.ts';
import { sidebar as siteSidebar } from '../src/navigation.ts';
import { loadPublicSources, type PublicSources } from '../scripts/lib/sources.ts';
import type { ScanContext } from '../scripts/scan-dist.ts';
import {
  LLMS_FILE, PRIORITY_ROUTES, buildIndex, emit, generate, indexProblems, pageMeta, parseIndex, render,
  type LlmsIndex, type NavigationItem, type Options, type Site,
} from '../scripts/llms-txt.ts';
import { sources as fixtureSources, tree } from './support.ts';

const SITE: Site = { title: 'Example Docs', summary: 'Developer documentation for Example.', origin: 'https://docs.example.test' };

const SCAN: ScanContext = {
  allowedSecrets: new Set(),
  apiKeyPlaceholder: wireContract.apiKeyPlaceholder,
  publishedPaths: new Set(),
  containerNames: ['backend'],
  allowedEmails: new Set(),
};

const SIDEBAR: NavigationItem[] = [
  { label: 'Home', link: '/' },
  { label: 'Quickstart', slug: 'quickstart' },
  { label: 'Concepts', items: [
    { label: 'Webhook signatures', slug: 'concepts/webhook-signatures' },
    { label: 'Delivery lifecycle', slug: 'concepts/delivery-lifecycle' },
  ] },
  { label: 'API reference', items: [
    { label: 'Overview', slug: 'api' },
    { label: 'Authentication', slug: 'api/authentication' },
    { label: 'Events', items: [{ label: 'Send event', link: '/api/events/send-event/' }] },
  ] },
  { label: 'Changelog', slug: 'changelog' },
];

const ROUTES = ['/', '/quickstart/', '/concepts/webhook-signatures/', '/concepts/delivery-lifecycle/', '/api/', '/api/authentication/', '/changelog/'];

function manifest(overrides: Partial<PublicSources> = {}): PublicSources {
  return fixtureSources({
    pages: ROUTES.map((route) => ({ file: `docs-site/src/content/docs${route === '/' ? '/index' : route.replace(/\/$/, '')}.mdx`, route })),
    generatedRoutes: ['/404.html', '/api/events/send-event/'],
    ...overrides,
  });
}

/** A built page as Starlight emits its head: canonical link, og:title and meta description. */
function built(route: string, title: string, description: string, origin = SITE.origin): string {
  return `<!DOCTYPE html><html><head><title>${title} | Example Docs</title><link rel="canonical" href="${origin}${route}"/>`
    + `<meta property="og:title" content="${title}"/><meta name="description" content="${description}"/></head><body></body></html>`;
}

function release(indexable: boolean): string {
  return JSON.stringify({ tag: 'v0.4.1', commit: null, buildDate: null, preview: false, archive: false, prefix: '', indexable });
}

/** A built tree of the fixture manifest; `extra` adds or replaces files. */
function dist(indexable: boolean, extra: Record<string, string> = {}): string {
  const pages: Record<string, string> = {
    'index.html': built('/', 'Developer documentation', 'The home page.'),
    'quickstart/index.html': built('/quickstart/', 'Quickstart', 'Send a first event.'),
    'concepts/webhook-signatures/index.html': built('/concepts/webhook-signatures/', 'Webhook signatures', 'How requests are signed.'),
    'concepts/delivery-lifecycle/index.html': built('/concepts/delivery-lifecycle/', 'Delivery lifecycle', 'The states of a delivery.'),
    'api/index.html': built('/api/', 'API reference', 'The machine API.'),
    'api/authentication/index.html': built('/api/authentication/', 'Authentication', 'Every request carries an API key &amp; a project.'),
    'api/events/send-event/index.html': built('/api/events/send-event/', 'Send event', 'Accept an event for asynchronous processing'),
    'changelog/index.html': built('/changelog/', 'Changelog', 'What changed in each release.'),
    '404.html': built('/404/', 'Not found', 'Not found.'),
  };
  return tree({ 'release.json': release(indexable), ...pages, ...extra });
}

function options(directory: string, overrides: Partial<Options> = {}): Options {
  return { sidebar: SIDEBAR, sources: manifest(), root: directory, site: SITE, scan: SCAN, allowedPhrases: [], ...overrides };
}

const EXPECTED = `# Example Docs

> Developer documentation for Example.

## Start here

The quickstart, then the API reference and the pages on authentication, webhook signatures, retries, idempotency and replay.

- [Quickstart](https://docs.example.test/quickstart/): Send a first event.
- [API reference](https://docs.example.test/api/): The machine API.
- [Authentication](https://docs.example.test/api/authentication/): Every request carries an API key & a project.
- [Webhook signatures](https://docs.example.test/concepts/webhook-signatures/): How requests are signed.

## Concepts

- [Delivery lifecycle](https://docs.example.test/concepts/delivery-lifecycle/): The states of a delivery.

## API reference

- [Send event](https://docs.example.test/api/events/send-event/): Accept an event for asynchronous processing

## Other pages

- [Changelog](https://docs.example.test/changelog/): What changed in each release.
`;

describe('llms.txt index', () => {
  // ==================== GENERATION TESTS ====================

  test('givenBuiltManifestPages_whenGenerated_thenPriorityPagesFirstThenSidebarGroupsInTheSpecFormat', () => {
    // Given
    const directory = dist(true);

    // When
    const { text, problems } = generate(directory, options(directory));

    // Then
    assert.deepEqual(problems, []);
    assert.equal(text, EXPECTED);
  });

  test('givenBuiltPage_whenItsHeadIsRead_thenTitleDescriptionAndCanonicalUrlWithEntitiesDecoded', () => {
    // Given
    const html = built('/api/', 'Errors &amp; problems', 'Problem details &#x26; codes.');

    // When
    const meta = pageMeta(html);

    // Then
    assert.deepEqual(meta, { title: 'Errors & problems', description: 'Problem details & codes.', canonical: `${SITE.origin}/api/` });
    assert.equal(pageMeta('<html><head><title>x</title></head></html>'), null);
  });

  test('givenIndex_whenRenderedAndParsed_thenTheSameIndexComesBack', () => {
    // Given
    const directory = dist(true);
    const { index } = buildIndex(directory, options(directory));

    // When
    const parsed = parseIndex(render(index));

    // Then
    assert.deepEqual(parsed, { index, problems: [] });
  });

  test('givenPriorityPageOutsideTheBuildsRelease_whenGenerated_thenSkippedWithoutAProblem', () => {
    // Given: the authentication page is listed but its since lies after the build's release
    const directory = dist(true);
    const pages = manifest().pages;
    const authentication = pages.find((page) => page.route === '/api/authentication/')!;
    writeFileSync(path.join(directory, 'auth.mdx'), '---\ntitle: Authentication\ndescription: x\nsince: 9.0.0\n---\n');
    const sources = manifest({ pages: pages.map((page) => (page === authentication ? { ...page, file: 'auth.mdx' } : page)) });

    // When
    const { text, problems } = generate(directory, options(directory, { sources }));

    // Then
    assert.deepEqual(problems, []);
    assert.doesNotMatch(text, /\/api\/authentication\//);
  });

  test('givenPriorityRoutes_whenCompared_thenEachIsARouteOfThePublicPageManifest', () => {
    // Given
    const published = loadPublicSources();
    const routes = new Set([...published.pages.map((page) => page.route), ...published.generatedRoutes]);

    // Then: a renamed or removed page cannot silently drop out of the prioritised list
    assert.deepEqual(PRIORITY_ROUTES.filter((route) => !routes.has(route)), []);
    for (const route of ['/quickstart/', '/api/', '/api/authentication/', '/concepts/webhook-signatures/',
      '/concepts/retries-and-duplicates/', '/api/idempotency/', '/concepts/replay-and-dead-letters/']) {
      assert.ok(PRIORITY_ROUTES.includes(route), `${route} is prioritised (MW-Q30)`);
    }
  });

  test('givenTheSiteSidebar_whenItsRoutesAreCompared_thenEveryOneIsInThePublicPageManifest', () => {
    // Given
    const published = loadPublicSources();
    const routes = new Set([...published.pages.map((page) => page.route), ...published.generatedRoutes]);
    const leaves = (items: NavigationItem[]): string[] => items.flatMap((item) => (item.items ? leaves(item.items)
      : [item.link ?? `/${item.slug}/`]));

    // Then
    assert.deepEqual(leaves(siteSidebar as NavigationItem[]).filter((route) => !routes.has(route)), []);
  });

  // ==================== VALIDATION TESTS ====================

  test('givenSidebarRouteOutsideTheManifest_whenGenerated_thenRefused', () => {
    // Given: a page that the allowlist does not publish, such as an internal runbook
    const directory = dist(true, { 'runbooks/restore/index.html': built('/runbooks/restore/', 'Restore', 'Internal.') });
    const sidebar = [...SIDEBAR, { label: 'Restore', link: '/runbooks/restore/' }];

    // When
    const { text, problems } = generate(directory, options(directory, { sidebar }));

    // Then
    assert.match(problems.join('\n'), /\/runbooks\/restore\/ is not a page of the public page manifest/);
    assert.doesNotMatch(text, /runbooks/);
  });

  test('givenManifestPageThatWasNotBuilt_whenGenerated_thenRefused', () => {
    // Given
    const directory = dist(true);
    rmSync(path.join(directory, 'concepts', 'delivery-lifecycle'), { recursive: true });

    // When
    const { problems } = generate(directory, options(directory));

    // Then
    assert.match(problems.join('\n'), /\/concepts\/delivery-lifecycle\/ was not built/);
  });

  test('givenBuiltPageWithoutADescription_whenGenerated_thenRefused', () => {
    // Given
    const directory = dist(true, { 'quickstart/index.html': '<html><head><title>Quickstart</title></head></html>' });

    // When
    const { problems } = generate(directory, options(directory));

    // Then
    assert.match(problems.join('\n'), /\/quickstart\/ has no og:title, meta description or canonical link/);
  });

  test('givenPageWhoseCanonicalUrlIsAnotherHost_whenGenerated_thenRefused', () => {
    // Given: a page whose canonical link names a staging host
    const directory = dist(true, { 'quickstart/index.html': built('/quickstart/', 'Quickstart', 'x', 'https://staging.example.test') });

    // When
    const { problems } = generate(directory, options(directory));

    // Then
    assert.match(problems.join('\n'), /canonical URL https:\/\/staging\.example\.test\/quickstart\/ is not https:\/\/docs\.example\.test\/quickstart\//);
  });

  test('givenValidIndexText_whenChecked_thenNoProblem', () => {
    // Given
    const routes = new Set(['/quickstart/', '/api/', '/api/authentication/', '/concepts/webhook-signatures/',
      '/concepts/delivery-lifecycle/', '/api/events/send-event/', '/changelog/']);

    // When
    const problems = indexProblems(EXPECTED, { origin: SITE.origin, routes, built: routes, scan: SCAN, allowedPhrases: [] });

    // Then
    assert.deepEqual(problems, []);
  });

  test('givenIndexListingAForbiddenPage_whenChecked_thenEachIsRefused', () => {
    // Given
    const routes = new Set(['/quickstart/']);
    const check = (line: string) => indexProblems(`# Example Docs\n\n> Summary.\n\n## Pages\n\n${line}\n`,
      { origin: SITE.origin, routes, built: routes, scan: SCAN, allowedPhrases: [] }).join('\n');

    // Then
    assert.match(check('- [Staging](https://staging.example.test/quickstart/): x'), /not on https:\/\/docs\.example\.test/);
    assert.match(check('- [Runbook](https://docs.example.test/runbooks/restore/): x'), /not a published page of this build/);
    assert.match(check('- [Runbook](https://docs.example.test/runbooks/restore/): x'), /names internal or unpublished material/);
    assert.match(check('- [Beta](https://docs.example.test/beta-endpoints/): x'), /names internal or unpublished material/);
    assert.match(check('- [Insecure](http://docs.example.test/quickstart/): x'), /not on https:\/\/docs\.example\.test/);
    assert.match(check('- [Query](https://docs.example.test/quickstart/?a=1): x'), /query or fragment/);
    assert.match(check('- [Relative](quickstart/): x'), /not an absolute URL/);
  });

  test('givenListedPageThatWasNotBuilt_whenChecked_thenRefusedAsABrokenLink', () => {
    // Given
    const problems = indexProblems('# Example Docs\n\n> Summary.\n\n## Pages\n\n- [Quickstart](https://docs.example.test/quickstart/): x\n',
      { origin: SITE.origin, routes: new Set(['/quickstart/']), built: new Set(), scan: SCAN, allowedPhrases: [] });

    // Then
    assert.match(problems.join('\n'), /https:\/\/docs\.example\.test\/quickstart\/ does not resolve to a built page/);
  });

  test('givenIndexTextWithAForbiddenClaimASecretOrAnInternalHost_whenChecked_thenTheGatesRefuseIt', () => {
    // Given
    const routes = new Set(['/quickstart/']);
    const check = (description: string) => indexProblems(
      `# Example Docs\n\n> Summary.\n\n## Pages\n\n- [Quickstart](https://docs.example.test/quickstart/): ${description}\n`,
      { origin: SITE.origin, routes, built: routes, scan: SCAN, allowedPhrases: [] }).join('\n');

    // Then
    assert.match(check('Guaranteed delivery of every event.'), /guaranteed delivery/);
    assert.match(check('Exactly once delivery of events.'), /exactly once/);
    assert.match(check('Ask ops@example.org.'), /email-address/);
    assert.match(check('Call localhost first.'), /internal-host/);
    assert.match(check(`Use whsec_${'A'.repeat(43)}=.`), /signing-secret/);
    assert.match(check('Read docs/RUNBOOK.md first.'), /internal-path/);
  });

  test('givenMalformedIndexText_whenChecked_thenTheSpecStructureIsEnforced', () => {
    // Given
    const check = (text: string) => indexProblems(text, { origin: SITE.origin, routes: new Set(), built: new Set(), scan: SCAN, allowedPhrases: [] }).join('\n');

    // Then
    assert.match(check('> Summary.\n'), /the first line must be an H1 title/);
    assert.match(check('# Title\n\n## Pages\n\n- x\n'), /a blockquote summary must follow the title/);
    assert.match(check('# Title\n\n> Summary.\n\n## Pages\n\n- not a link\n'), /not a file-list item/);
    assert.match(check('# Title\n\n> Summary.\n\nSome details.\n'), /lies before the first section/);
    assert.match(check('# Title\n\n> Summary.\n\n## Pages\n\n- [A](https://docs.example.test/a/): x'), /must end with a line break/);
    assert.match(check(`# Title\n\n> Summary.\n\n## Pages\n\n${'- [A](https://docs.example.test/a/): x\n'.repeat(500)}`), /more than 16384 bytes/);
  });

  // ==================== EMISSION TESTS ====================

  test('givenIndexableBuild_whenEmitted_thenTheIndexIsWritten', () => {
    // Given
    const directory = dist(true);

    // When
    const problems = emit(directory, options(directory));

    // Then
    assert.deepEqual(problems, []);
    assert.equal(readFileSync(path.join(directory, LLMS_FILE), 'utf8'), EXPECTED);
  });

  test('givenNoindexBuild_whenEmitted_thenNoIndexIsWritten', () => {
    // Given: every build before the launch (src/launch.ts) and every preview or archived copy
    const directory = dist(false);

    // When
    const problems = emit(directory, options(directory));

    // Then
    assert.deepEqual(problems, []);
    assert.equal(existsSync(path.join(directory, LLMS_FILE)), false);
  });

  test('givenInvalidIndexInAnIndexableBuild_whenEmitted_thenNothingIsWrittenAndTheBuildFails', () => {
    // Given
    const directory = dist(true, { 'quickstart/index.html': built('/quickstart/', 'Quickstart', 'Real-time delivery.') });

    // When
    const problems = emit(directory, options(directory));

    // Then
    assert.match(problems.join('\n'), /real-time/);
    assert.equal(existsSync(path.join(directory, LLMS_FILE)), false);
  });

  // ==================== GATE TESTS ====================

  test('givenNoindexBuildWithAnIndex_whenChecked_thenRefused', () => {
    // Given
    const directory = dist(false, { [LLMS_FILE]: EXPECTED });

    // When
    const problems = emit(directory, { ...options(directory), check: true });

    // Then
    assert.match(problems.join('\n'), /llms\.txt is published by a build that is not indexable/);
  });

  test('givenIndexableBuildWithoutOrWithAStaleIndex_whenChecked_thenRefused', () => {
    // Given
    const missing = dist(true);
    const stale = dist(true, { [LLMS_FILE]: EXPECTED.replace('Send a first event.', 'Old text.') });

    // Then
    assert.match(emit(missing, { ...options(missing), check: true }).join('\n'), /the indexable build has no llms\.txt/);
    assert.match(emit(stale, { ...options(stale), check: true }).join('\n'), /llms\.txt differs from the index generated from this build/);
  });

  test('givenDirectoryNamedLlmsTxt_whenChecked_thenRefusedInEitherBuild', () => {
    // Given: a non-regular file of that name, which the gate reads nothing from
    const noindex = dist(false);
    const indexable = dist(true);
    mkdirSync(path.join(noindex, LLMS_FILE));
    mkdirSync(path.join(indexable, LLMS_FILE));

    // When
    const refusedNoindex = emit(noindex, { ...options(noindex), check: true }).join('\n');
    const refusedIndexable = emit(indexable, { ...options(indexable), check: true }).join('\n');

    // Then
    assert.match(refusedNoindex, /llms\.txt is published by a build that is not indexable/);
    assert.match(refusedIndexable, /the indexable build has no llms\.txt/);
  });

  test('givenNoindexBuild_whenChecked_thenTheWouldBeIndexIsStillValidated', () => {
    // Given: today's builds publish no index, but the one the launch would publish is checked on each
    const directory = dist(false, { 'quickstart/index.html': built('/quickstart/', 'Quickstart', 'Guaranteed delivery.') });

    // When
    const problems = emit(directory, { ...options(directory), check: true });

    // Then
    assert.match(problems.join('\n'), /guaranteed delivery/);
  });

  test('givenArchivedCopy_whenChecked_thenOnlyTheAbsenceOfAnIndexIsRequired', () => {
    // Given: an archived copy's canonical links name the latest documentation (src/route-data.ts)
    const archived = JSON.stringify({ tag: 'v0.3.2', commit: null, buildDate: null, preview: false, archive: true, prefix: '/v0.3', indexable: false });
    const clean = dist(false, { 'release.json': archived, 'quickstart/index.html': built('/quickstart/', 'Quickstart', 'x', 'https://elsewhere.test') });
    const published = dist(false, { 'release.json': archived, [LLMS_FILE]: EXPECTED });

    // Then
    assert.deepEqual(emit(clean, { ...options(clean), check: true }), []);
    assert.match(emit(published, { ...options(published), check: true }).join('\n'), /not indexable/);
  });

  test('givenIndexOfTheIndexableBuild_whenChecked_thenPasses', () => {
    // Given
    const directory = dist(true, { [LLMS_FILE]: EXPECTED });

    // Then
    assert.deepEqual(emit(directory, { ...options(directory), check: true }), []);
  });

  test('givenSentinelBrand_whenGenerated_thenTitleSummaryAndUrlsFollowTheRegistryValues', () => {
    // Given: the rebrand test's values (scripts/rebrand-test.ts)
    const directory = dist(true);
    const site: Site = { title: 'Sentinelbrand Docs', summary: 'Developer documentation for Sentinelbrand.', origin: SITE.origin };

    // When
    const index: LlmsIndex = buildIndex(directory, options(directory, { site })).index;

    // Then
    assert.equal(index.title, 'Sentinelbrand Docs');
    assert.equal(index.summary, 'Developer documentation for Sentinelbrand.');
    assert.doesNotMatch(render(index), /Example/);
  });
});
