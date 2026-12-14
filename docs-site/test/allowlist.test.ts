// Unit tests of scripts/check-allowlist.ts (Section 6.2). Red first: each fixture breaks one rule.
import assert from 'node:assert/strict';
import path from 'node:path';
import { describe, test } from 'node:test';
import { brand, contacts } from '../src/brand.ts';
import { check, IMAGE_DIRECTORY_MAX_BYTES, IMAGE_MAX_BYTES, linkProblem, routeOf } from '../scripts/check-allowlist.ts';
import { SITE_ROOT as SITE } from '../scripts/lib/paths.ts';
import { page, sources, tree } from './support.ts';

const CONTENT = '---\ntitle: Home\ndescription: Home.\n---\n\nText.\n';

function repository(extra: Record<string, string | Buffer> = {}): string {
  return tree({
    'docs-site/src/content/docs/index.mdx': CONTENT,
    'docs/receiving-webhooks.md': '# Receiver\n',
    'docs-site/dist/index.html': page('<a href="/">Home</a>'),
    'docs-site/dist/404.html': page('Not found'),
    'docs-site/dist/_astro/page.js': '',
    'docs-site/dist/release.json': '{"tag":null,"preview":true}',
    ...extra,
  });
}

function run(root: string, overrides = {}): string[] {
  return check({ root, dist: path.join(root, 'docs-site', 'dist'), sources: sources(overrides) });
}

describe('allowlist', () => {
  // ==================== PASSING FIXTURE ====================

  test('givenListedPagesRoutesAndOutputs_whenAllowlistChecked_thenNoViolations', () => {
    // Given
    const root = repository();

    // When
    const violations = run(root);

    // Then
    assert.deepEqual(violations, []);
  });

  // ==================== SOURCE RULES ====================

  test('givenUnlistedContentFile_whenAllowlistChecked_thenFails', () => {
    // Given: a page file that public-sources.json does not list
    const root = repository({ 'docs-site/src/content/docs/internal.md': CONTENT });

    // When
    const violations = run(root);

    // Then
    assert.ok(violations.some((violation) => violation.includes('internal.md is not listed')), violations.join('\n'));
  });

  test('givenFileInPublicOtherThanTheFavicon_whenAllowlistChecked_thenFails', () => {
    // Given: a first-party script under public/ named like Pagefind's output, and the favicon
    const root = repository({ 'docs-site/public/pagefind/x.js': 'console.log(1)', 'docs-site/public/favicon.svg': '<svg/>' });

    // When
    const violations = run(root);

    // Then: only the script is refused
    assert.deepEqual(violations.filter((violation) => violation.includes('public/')),
      ['allowlist: docs-site/public/pagefind/x.js is in public/, which may hold only docs-site/public/favicon.svg']);
  });

  test('givenAssetNotPublished_whenAllowlistChecked_thenFails', () => {
    // Given: two images under src/assets/ (a page imports them into the build), one of them published
    const root = repository({ 'docs-site/src/assets/tour/listed.png': 'png', 'docs-site/src/assets/tour/stray.png': 'png' });

    // When
    const violations = run(root, { published: ['docs/receiving-webhooks.md', 'docs-site/src/assets/tour/listed.png'] });

    // Then: only the unpublished image is refused
    assert.deepEqual(violations, ['allowlist: docs-site/src/assets/tour/stray.png is under src/assets/, which may hold only files public-sources.json publishes']);
  });

  test('givenOversizedImagesUnderAssets_whenAllowlistChecked_thenEachLimitFails', () => {
    // Given: one image over the 200 KB of an image, and a directory whose images together pass 120 KB
    const images = {
      'docs-site/src/assets/big/one.png': Buffer.alloc(IMAGE_MAX_BYTES + 1),
      'docs-site/src/assets/tour/a.png': Buffer.alloc(IMAGE_DIRECTORY_MAX_BYTES / 2),
      'docs-site/src/assets/tour/b.png': Buffer.alloc(IMAGE_DIRECTORY_MAX_BYTES / 2 + 1),
      'docs-site/src/assets/small/c.png': Buffer.alloc(1024),
    };
    const root = repository(images);

    // When
    const violations = run(root, { published: ['docs/receiving-webhooks.md', ...Object.keys(images)] });

    // Then
    assert.deepEqual(violations, [
      `allowlist: docs-site/src/assets/big/one.png has ${IMAGE_MAX_BYTES + 1} bytes, more than an image's ${IMAGE_MAX_BYTES}`,
      `allowlist: docs-site/src/assets/big/ holds ${IMAGE_MAX_BYTES + 1} bytes of images, more than ${IMAGE_DIRECTORY_MAX_BYTES}`,
      `allowlist: docs-site/src/assets/tour/ holds ${IMAGE_DIRECTORY_MAX_BYTES + 1} bytes of images, more than ${IMAGE_DIRECTORY_MAX_BYTES}`,
    ]);
  });

  test('givenRepositoryTourImages_whenMeasured_thenWithinTheLimits', () => {
    // When: the committed screenshots (the same rule over the real tree)
    const violations = check({ dist: path.join(SITE, 'dist-missing') }).filter((violation) => violation.includes('bytes'));

    // Then
    assert.deepEqual(violations, []);
  });

  test('givenListedFileMissing_whenAllowlistChecked_thenFails', () => {
    // When
    const violations = run(repository(), { published: ['docs/receiving-webhooks.md', 'docs-site/samples/node/missing.mjs'] });

    // Then
    assert.ok(violations.some((violation) => violation.includes('missing.mjs does not exist')), violations.join('\n'));
  });

  test('givenListedPageMissingOrADirectory_whenAllowlistChecked_thenFailsOncePerPage', () => {
    // Given: one listed page that does not exist and one that is a directory
    const root = repository({ 'docs-site/src/content/docs/guide.mdx/index.mdx': CONTENT });
    const pages = [{ file: 'docs-site/src/content/docs/index.mdx', route: '/' },
      { file: 'docs-site/src/content/docs/missing.mdx', route: '/missing/' },
      { file: 'docs-site/src/content/docs/guide.mdx', route: '/guide/' }];

    // When
    const violations = run(root, { pages }).filter((violation) => violation.includes('listed page'));

    // Then
    assert.deepEqual(violations, [
      'allowlist: listed page docs-site/src/content/docs/missing.mdx does not exist or is not a regular file',
      'allowlist: listed page docs-site/src/content/docs/guide.mdx does not exist or is not a regular file',
    ]);
  });

  test('givenPageImportingOutsideTheSite_whenAllowlistChecked_thenFails', () => {
    // Given: a page that imports a repository file directly, around the public-content loader
    const root = repository({ 'docs-site/src/content/docs/index.mdx': `${CONTENT}\nimport x from '../../../../docs/architecture.md';\n` });

    // When
    const violations = run(root);

    // Then
    assert.ok(violations.some((violation) => violation.includes('imports ../../../../docs/architecture.md')), violations.join('\n'));
  });

  test('givenNestedComponentImportLeavingTheComponents_whenAllowlistChecked_thenFails', () => {
    // Given: a nested component import is allowed; one that climbs out through a .. segment is not
    const root = repository({ 'docs-site/src/content/docs/index.mdx': `${CONTENT}
import Fields from '../../components/reference/Fields.astro';
import x from '../../components/../../scripts/lib/sources.ts';
` });

    // When
    const violations = run(root).filter((violation) => violation.includes(' imports '));

    // Then
    assert.deepEqual(violations, ['allowlist: docs-site/src/content/docs/index.mdx imports '
      + "../../components/../../scripts/lib/sources.ts, outside docs-site/src/ and Starlight's components"]);
  });

  test('givenSampleNotPublished_whenAllowlistChecked_thenFails', () => {
    // Given
    const root = repository({ 'docs-site/src/content/docs/index.mdx': `${CONTENT}\n<Sample path="docs-site/samples/node/secret.mjs" lang="js" />\n` });

    // When
    const violations = run(root);

    // Then
    assert.ok(violations.some((violation) => violation.includes('includes docs-site/samples/node/secret.mjs')), violations.join('\n'));
  });

  test('givenLinkIntoInternalDocs_whenAllowlistChecked_thenFails', () => {
    // Given: a built page linking to an engineering document on GitHub and a source link to docs/
    const internal = `https://github.com/${brand.github.owner}/${brand.github.repository}/blob/main/docs/architecture.md`;
    const root = repository({
      'docs-site/dist/index.html': page(`<a href="${internal}">architecture</a>`),
      'docs-site/src/content/docs/index.mdx': `${CONTENT}\nSee [the runbook](../../../../docs/runbooks/README.md).\n`,
    });

    // When
    const violations = run(root);

    // Then
    assert.ok(violations.some((violation) => violation.includes('links into the repository')), violations.join('\n'));
    assert.ok(violations.some((violation) => violation.includes('a repository path')), violations.join('\n'));
  });

  // ==================== LINK RULES ====================

  test('givenLinksOfEveryKind_whenClassified_thenOnlyAllowedOnesPass', () => {
    const repository = `https://github.com/${brand.github.owner}/${brand.github.repository}`;
    const cases: [string, boolean][] = [
      ['/quickstart/', true],
      ['#headers', true],
      [`${repository}/blob/main/SECURITY.md`, true],
      [`${repository}/blob/main/LICENSE`, true],
      ['https://www.standardwebhooks.com/', true],
      [`https://${brand.hosts.docs}/quickstart/`, true],
      [`${repository}/blob/main/docs/openapi.yaml`, false],
      [`${repository}/tree/main/backend`, false],
      ['https://cdn.example.com/script.js', false],
      ['http://www.standardwebhooks.com/', false],
    ];
    for (const [href, allowed] of cases) {
      // When
      const problem = linkProblem(href, sources());

      // Then
      assert.equal(problem === null, allowed, `${href}: ${problem}`);
    }
  });

  test('givenContactLinks_whenClassified_thenOnlyThePublishedContactsPass', () => {
    // Given: the support page's links (step DD.4) to the published contacts of src/brand.ts
    const repository = `https://github.com/${brand.github.owner}/${brand.github.repository}`;
    const cases: [string, boolean][] = [
      [`mailto:${contacts.support}`, true],
      [contacts.securityReport, true],
      ['mailto:someone@example.com', false],
      [`mailto:${contacts.support}?cc=someone@example.com`, false],
      [`${repository}/security/advisories`, false],
      [`${repository}/security/advisories/new?title=x`, false],
    ];
    for (const [href, allowed] of cases) {
      // When
      const problem = linkProblem(href, sources());

      // Then
      assert.equal(problem === null, allowed, `${href}: ${problem}`);
    }
  });

  // ==================== BUILD OUTPUT RULES ====================

  test('givenBuiltRouteNotListed_whenAllowlistChecked_thenFails', () => {
    // Given: the build emitted a page nobody listed
    const root = repository({ 'docs-site/dist/drafts/index.html': page('Draft') });

    // When
    const violations = run(root);

    // Then
    assert.ok(violations.some((violation) => violation.includes('emitted /drafts/')), violations.join('\n'));
  });

  test('givenListedRouteNotBuilt_whenAllowlistChecked_thenFails', () => {
    // When
    const violations = run(repository(), { pages: [{ file: 'docs-site/src/content/docs/index.mdx', route: '/' },
      { file: 'docs-site/src/content/docs/index.mdx', route: '/quickstart/' }] });

    // Then
    assert.ok(violations.some((violation) => violation.includes('/quickstart/ was not built')), violations.join('\n'));
  });

  test('givenUnlistedNonHtmlOutput_whenAllowlistChecked_thenFails', () => {
    // Given: server code that a compromised dependency could try to ship (Section 8.6)
    const root = repository({ 'docs-site/dist/_worker.js': 'export default {}' });

    // When
    const violations = run(root);

    // Then
    assert.ok(violations.some((violation) => violation.includes('_worker.js, which is not a listed output')), violations.join('\n'));
  });

  test('givenCombinedTreeWithAnOlderVersion_whenAllowlistChecked_thenItsRoutesAreItsOwnAndItsFilesListedOutputs', () => {
    // Given: a combined tree (step DD.4) with v0.3.2 under /v0.3/, listed in versions.json
    const older = {
      'docs-site/dist/versions.json': '{"latest":{"tag":"v0.4.0"},"versions":[{"tag":"v0.3.2","prefix":"/v0.3/"}]}',
      'docs-site/dist/v0.3/index.html': page('<a href="/v0.3/">Home</a>'),
      'docs-site/dist/v0.3/guide/index.html': page('Guide'),
      'docs-site/dist/v0.3/_astro/a.js': '',
      'docs-site/dist/v0.3/release.json': '{}',
    };

    // When
    const clean = run(repository(older), { outputs: ['_astro/', 'release.json', 'versions.json'] });
    const extra = run(repository({ ...older, 'docs-site/dist/v0.3/_worker.js': '', 'docs-site/dist/v0.2/index.html': page('x') }),
      { outputs: ['_astro/', 'release.json', 'versions.json'] });

    // Then: an unlisted file in the older tree and a directory versions.json does not list fail
    assert.deepEqual(clean, []);
    assert.deepEqual(extra, ['allowlist: the build emitted /v0.2/, which public-sources.json does not list',
      'allowlist: the build emitted v0.3/_worker.js, which is not a listed output']);
  });

  test('givenBuiltHtmlPaths_whenRouted_thenStarlightRoutes', () => {
    assert.equal(routeOf('index.html'), '/');
    assert.equal(routeOf('guides/verify-signatures/index.html'), '/guides/verify-signatures/');
    assert.equal(routeOf('404.html'), '/404.html');
  });
});
