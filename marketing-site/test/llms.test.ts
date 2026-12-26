// scripts/llms-txt.ts, the marketing site's llms.txt index (decision MW-Q30): generated at build time
// from the site's page manifest (src/config/site.ts), written only while indexing.marketing is true
// (MW-D22), and refused by the gate when it lists anything but a built, published page of the site.
import assert from 'node:assert/strict';
import { existsSync, mkdirSync, mkdtempSync, readFileSync, rmSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import path from 'node:path';
import { after, test } from 'node:test';
import { indexing, routes } from '../src/config/site.ts';
import {
  LISTED_SECTIONS, LLMS_FILE, POST_DEPLOY_CHECK, UNLISTED_ROUTES, buildIndex, emit, indexProblems, launchPrerequisites, pageMeta, parseIndex, render,
  type Options, type Site,
} from '../scripts/llms-txt.ts';

const SITE: Site = { title: 'Example', origin: 'https://www.example.test' };
const CONTEXT = { published: 'Sign with whsec_AQIDBAUGBwgJCgsMDQ4PEBESExQVFhcYGRobHB0eHyA=.', publishedPaths: ['docs/receiving-webhooks.md'] };
const SECTIONS = [
  { heading: 'Product', routes: ['/how-it-works/', '/security/'] },
  { heading: 'Private beta', routes: ['/early-access/'] },
];

const created: string[] = [];
after(() => created.forEach((directory) => rmSync(directory, { recursive: true, force: true })));

/** A built page's head as src/layouts/Base.astro writes it. */
function built(route: string, title: string, description: string, origin = SITE.origin): string {
  const full = title === SITE.title ? title : `${title} | ${SITE.title}`;
  return `<!doctype html><html lang="en"><head><title>${full}</title><meta name="description" content="${description}" />`
    + `<meta property="og:title" content="${full}" /><meta property="og:url" content="${origin}${route}" /></head><body></body></html>`;
}

function dist(extra: Record<string, string> = {}): string {
  const root = mkdtempSync(path.join(tmpdir(), 'marketing-llms-'));
  created.push(root);
  const files: Record<string, string> = {
    'index.html': built('/', 'Example', 'One API for durable events.'),
    'how-it-works/index.html': built('/how-it-works/', 'How it works', 'The delivery contract &amp; its chapters.'),
    'security/index.html': built('/security/', 'Security', 'How requests are scoped.'),
    'early-access/index.html': built('/early-access/', 'Join the beta waitlist', 'Join the beta waitlist'),
    'privacy/index.html': built('/privacy/', 'Privacy', 'The privacy notice is not published yet.'),
    ...extra,
  };
  for (const [relative, content] of Object.entries(files)) {
    mkdirSync(path.dirname(path.join(root, relative)), { recursive: true });
    writeFileSync(path.join(root, relative), content);
  }
  return root;
}

function options(overrides: Partial<Options> = {}): Options {
  return { site: SITE, sections: SECTIONS, indexable: true, publication: CONTEXT, publicHosts: [], domain: 'brand.test',
    claims: [], allowed: [], ...overrides };
}

const EXPECTED = `# Example

> One API for durable events.

## Product

- [How it works](https://www.example.test/how-it-works/): The delivery contract & its chapters.
- [Security](https://www.example.test/security/): How requests are scoped.

## Private beta

- [Join the beta waitlist](https://www.example.test/early-access/)
`;

// ==================== GENERATION TESTS ====================

test('givenBuiltPagesOfTheManifest_whenGenerated_thenTheSpecFormatWithEachPagesOwnTitleDescriptionAndUrl', () => {
  // Given
  const directory = dist();

  // When
  const { index, problems } = buildIndex(directory, options());

  // Then
  assert.deepEqual(problems, []);
  assert.equal(render(index), EXPECTED);
  assert.deepEqual(parseIndex(EXPECTED), { index, problems: [] });
});

test('givenPageWhoseDescriptionRepeatsItsTitle_whenGenerated_thenTheEntryHasNoNotes', () => {
  // Given: the fixture's early-access page describes itself with its own title
  const directory = dist();

  // When
  const entry = buildIndex(directory, options()).index.sections[1]!.entries[0]!;

  // Then: the notes would tell a reader nothing the link text does not
  assert.deepEqual(entry, { title: 'Join the beta waitlist', url: `${SITE.origin}/early-access/`, description: '' });
});

test('givenBuiltHead_whenRead_thenTheTitleLosesTheBrandSuffixAndEntitiesAreDecoded', () => {
  // Then
  assert.deepEqual(pageMeta(built('/faq/', 'FAQ &amp; more', 'Answers &#x26; more.'), SITE.title),
    { title: 'FAQ & more', description: 'Answers & more.', url: `${SITE.origin}/faq/` });
  assert.equal(pageMeta('<html><head><title>x</title></head></html>', SITE.title), null);
});

test('givenTheSiteRoutes_whenCompared_thenEachIsListedOrExcludedWithAReason', () => {
  // Given
  const listed = LISTED_SECTIONS.flatMap((section) => section.routes);

  // Then: a new page needs a deliberate decision before it can be published in the index
  for (const route of Object.values(routes)) {
    assert.ok(listed.includes(route) !== (route in UNLISTED_ROUTES), `${route} is either listed or excluded, not both or neither`);
  }
  // The legal pages wait for the MW.8 legal text; the launch change lists them or records why not.
  for (const route of ['/privacy/', '/terms/']) assert.match(UNLISTED_ROUTES[route] ?? '', /until the MW\.8 legal text is published/);
  assert.deepEqual(listed.filter((route, position) => listed.indexOf(route) !== position), []);
});

test('givenTheBrandSource_whenRead_thenIndexingIsOffUntilTheLaunch', () => {
  // Then (MW-D22): no build before the launch publishes an index
  assert.equal(indexing.marketing, false);
});

// ==================== VALIDATION TESTS ====================

test('givenPageThatWasNotBuiltOrHasAnotherUrl_whenGenerated_thenRefused', () => {
  // Given
  const missing = dist();
  rmSync(path.join(missing, 'security'), { recursive: true });
  const staging = dist({ 'security/index.html': built('/security/', 'Security', 'x', 'https://staging.example.test') });

  // Then
  assert.match(buildIndex(missing, options()).problems.join('\n'), /\/security\/ was not built/);
  assert.match(buildIndex(staging, options()).problems.join('\n'), /URL https:\/\/staging\.example\.test\/security\/ is not https:\/\/www\.example\.test\/security\//);
});

test('givenListedPageOutsideTheSiteRoutesOrAnUnpublishedOne_whenGenerated_thenRefused', () => {
  // Given
  const directory = dist({ 'runbooks/index.html': built('/runbooks/', 'Runbooks', 'Internal.') });

  // When
  const problems = buildIndex(directory, options({ sections: [{ heading: 'Pages', routes: ['/runbooks/', '/privacy/'] }] })).problems.join('\n');

  // Then
  assert.match(problems, /\/runbooks\/ is not a route of the site/);
  assert.match(problems, /\/privacy\/ is excluded from the index/);
});

test('givenValidIndex_whenChecked_thenNoProblem', () => {
  // Given
  const built = new Set(['/how-it-works/', '/security/', '/early-access/']);

  // Then
  assert.deepEqual(indexProblems(EXPECTED, { ...options(), routes: built, built }), []);
});

test('givenIndexWithAForbiddenLink_whenChecked_thenEachIsRefused', () => {
  // Given
  const listable = new Set(['/security/']);
  const check = (line: string) => indexProblems(`# Example\n\n> Summary.\n\n## Pages\n\n${line}\n`,
    { ...options(), routes: listable, built: listable }).join('\n');

  // Then
  assert.match(check('- [Security](https://staging.example.test/security/): x'), /not on https:\/\/www\.example\.test/);
  assert.match(check('- [Runbook](https://www.example.test/runbooks/): x'), /not a published page of the site/);
  assert.match(check('- [Runbook](https://www.example.test/runbooks/): x'), /names internal or unpublished material/);
  assert.match(check('- [Security](https://www.example.test/security/#reporting): x'), /query or fragment/);
  assert.match(check('- [Relative](security/): x'), /not an absolute URL/);
});

test('givenListedPageThatWasNotBuilt_whenChecked_thenRefusedAsABrokenLink', () => {
  // Then
  assert.match(indexProblems('# Example\n\n> Summary.\n\n## Pages\n\n- [Security](https://www.example.test/security/): x\n',
    { ...options(), routes: new Set(['/security/']), built: new Set() }).join('\n'), /does not resolve to a built page/);
});

test('givenIndexTextWithForbiddenWordingASecretOrAnInternalHost_whenChecked_thenTheGatesRefuseIt', () => {
  // Given
  const listable = new Set(['/security/']);
  const check = (description: string, overrides: Partial<Options> = {}) => indexProblems(
    `# Example\n\n> Summary.\n\n## Pages\n\n- [Security](https://www.example.test/security/): ${description}\n`,
    { ...options(overrides), routes: listable, built: listable }).join('\n');

  // Then
  assert.match(check('Guaranteed delivery.'), /forbidden \(delivery promise\)/);
  assert.match(check('Real-time webhooks.'), /forbidden \(delivery promise\)/);
  assert.match(check('Write to ops@example.org.'), /unpublished-contact/);
  assert.match(check('Run it on localhost:8080.'), /internal-host/);
  assert.match(check('See docs/runbooks/restore.md.'), /internal-path/);
  assert.match(check(`Use whsec_${'B'.repeat(43)}=.`), /secret-shape/);
  assert.match(check('See api.brand.test.'), /brand domain/);
  // A registered claim, shown verbatim, keeps its honest negative.
  assert.equal(check('It does not deliver exactly once.', { claims: [{ id: 'at-least-once', text: 'It does not deliver exactly once.' }] }), '');
});

test('givenMalformedIndex_whenChecked_thenTheFormatIsEnforced', () => {
  // Given
  const check = (text: string) => indexProblems(text, { ...options(), routes: new Set(), built: new Set() }).join('\n');

  // Then
  assert.match(check('> Summary.\n'), /the first line must be an H1 title/);
  assert.match(check('# Title\n\n## Pages\n'), /a blockquote summary must follow the title/);
  assert.match(check('# Title\n\n> Summary.\n\n## Pages\n\n- not a link\n'), /not a file-list item/);
  assert.match(check('# Title\n\n> Summary.\n\nDetails.\n'), /lies before the first section/);
  assert.match(check('# Title\n\n> Summary.\n\n## Pages'), /must end with a line break/);
});

// ==================== EMISSION AND GATE TESTS ====================

test('givenIndexingOn_whenEmitted_thenTheIndexIsWritten', () => {
  // Given
  const directory = dist();

  // When
  const problems = emit(directory, options());

  // Then
  assert.deepEqual(problems, []);
  assert.equal(readFileSync(path.join(directory, LLMS_FILE), 'utf8'), EXPECTED);
});

test('givenIndexingOff_whenEmitted_thenNoIndexIsWritten', () => {
  // Given: every build while indexing.marketing is false (MW-D22)
  const directory = dist({ [LLMS_FILE]: 'stale' });

  // When
  const problems = emit(directory, options({ indexable: false }));

  // Then
  assert.deepEqual(problems, []);
  assert.equal(existsSync(path.join(directory, LLMS_FILE)), false);
});

test('givenIndexingOnWithAReservedOrigin_whenEmitted_thenRefused', () => {
  // Given: the site's origin is still the reserved .invalid name of src/config/site.ts
  const site = { title: 'Example', origin: 'https://marketing-site.invalid' };
  const directory = dist(Object.fromEntries(['index.html', 'how-it-works/index.html', 'security/index.html', 'early-access/index.html']
    .map((file) => [file, built(file === 'index.html' ? '/' : `/${file.replace(/index\.html$/, '')}`, 'Example', 'x', site.origin)])));

  // When
  const problems = emit(directory, options({ site }));

  // Then
  assert.match(problems.join('\n'), /reserved \.invalid origin/);
  assert.equal(existsSync(path.join(directory, LLMS_FILE)), false);
});

test('givenIndexingOnWhileTheBuildIsStillNoindex_whenEmittedOrChecked_thenRefused', () => {
  // Given: indexing.marketing is true but a page keeps the noindex meta, or _headers the noindex header
  const page = dist({ 'security/index.html': built('/security/', 'Security', 'How requests are scoped.')
    .replace('</head>', '<meta name="robots" content="noindex, nofollow" /></head>') });
  const headers = dist({ _headers: '/*\n  X-Robots-Tag: noindex, nofollow\n' });

  // When
  const pageProblems = emit(page, options()).join('\n');
  const headerProblems = emit(headers, options()).join('\n');

  // Then: MW-Q30 publishes the index only while the site itself is indexed
  assert.match(pageProblems, /llms: \/security\/index\.html: noindex robots meta although indexing is on/);
  assert.match(headerProblems, /llms: _headers: \/\* sets X-Robots-Tag: noindex, nofollow although indexing is on/);
  assert.equal(existsSync(path.join(page, LLMS_FILE)), false);
  assert.equal(existsSync(path.join(headers, LLMS_FILE)), false);
  assert.match(emit(dist({ [LLMS_FILE]: EXPECTED, _headers: '/*\n  X-Robots-Tag: noindex\n' }), options({ check: true })).join('\n'),
    /X-Robots-Tag: noindex although indexing is on/);
});

test('givenNoPostDeployCheckOfTheListedUrls_whenPrerequisitesRead_thenIndexingCannotBeTurnedOn', () => {
  // Given: MW-Q30 needs every listed URL to be publicly accessible, which only a deploy check proves
  const root = dist({
    'scripts/check-deployment.ts': 'fetch every URL; expect 200',
    'scripts/check-comment.ts': '// TODO: request every URL of llms.txt\n',
    'scripts/check-commented.ts': "// import { parseIndex } from './llms-txt.ts';\n/* import { parseIndex } from './llms-txt.ts'; */\n",
    'scripts/check-other.ts': "import { parseIndex } from './other.ts';\n",
    'scripts/check-live.ts': "import { LLMS_FILE, parseIndex } from './llms-txt.ts';\nfor (const link of parseIndex(read(LLMS_FILE)).index.links) {}\n",
  });

  // Then
  assert.match(launchPrerequisites(null, root).join('\n'), /no post-deploy check requests every llms\.txt URL yet/);
  assert.match(launchPrerequisites('scripts/missing.ts', root).join('\n'), /scripts\/missing\.ts does not exist/);
  for (const script of ['check-deployment', 'check-comment', 'check-commented', 'check-other']) {
    assert.match(launchPrerequisites(`scripts/${script}.ts`, root).join('\n'),
      new RegExp(`scripts/${script}\\.ts does not import parseIndex from \\./llms-txt\\.ts`), script);
  }
  assert.deepEqual(launchPrerequisites('scripts/check-live.ts', root), []);
  // MW.5 names its post-deploy check, which requests every listed URL (test/check-deployment.test.ts).
  assert.equal(POST_DEPLOY_CHECK, 'scripts/check-deployment.ts');
  assert.deepEqual(launchPrerequisites(POST_DEPLOY_CHECK, path.resolve(import.meta.dirname, '..')), []);
});

test('givenAnUnmetLaunchPrerequisite_whenEmittedOrChecked_thenNoIndexIsPublished', () => {
  // Given
  const directory = dist();
  const prerequisites = ['llms: no post-deploy check requests every llms.txt URL yet'];

  // When
  const problems = emit(directory, options({ prerequisites }));

  // Then
  assert.deepEqual(problems, prerequisites);
  assert.equal(existsSync(path.join(directory, LLMS_FILE)), false);
  assert.deepEqual(emit(dist({ [LLMS_FILE]: EXPECTED }), options({ prerequisites, check: true })), prerequisites);
  assert.deepEqual(emit(dist(), options({ prerequisites, indexable: false, check: true })), []);
});

test('givenIndexingOff_whenChecked_thenAnIndexIsRefusedAndTheWouldBeIndexIsStillValidated', () => {
  // Given
  const published = dist({ [LLMS_FILE]: EXPECTED });
  const promising = dist({ 'security/index.html': built('/security/', 'Security', 'Guaranteed delivery.') });

  // Then
  assert.match(emit(published, options({ indexable: false, check: true })).join('\n'), /llms\.txt is published while indexing is off/);
  assert.match(emit(promising, options({ indexable: false, check: true })).join('\n'), /forbidden \(delivery promise\)/);
  assert.deepEqual(emit(dist(), options({ indexable: false, check: true })), []);
});

test('givenIndexingOn_whenChecked_thenAMissingOrStaleIndexIsRefused', () => {
  // Given
  const missing = dist();
  const stale = dist({ [LLMS_FILE]: EXPECTED.replace('How requests are scoped.', 'Old.') });
  const current = dist({ [LLMS_FILE]: EXPECTED });

  // Then
  assert.match(emit(missing, options({ check: true })).join('\n'), /no llms\.txt although indexing is on/);
  assert.match(emit(stale, options({ check: true })).join('\n'), /differs from the index generated from this build/);
  assert.deepEqual(emit(current, options({ check: true })), []);
});

test('givenSentinelBrand_whenGenerated_thenTheTitleFollowsTheBrandSource', () => {
  // Given: the rebrand test's sentinel (scripts/rebrand-test.ts)
  const site = { title: 'Sentinelbrand', origin: SITE.origin };
  const directory = dist({ 'how-it-works/index.html': built('/how-it-works/', 'How it works', 'x').replaceAll(' | Example', ' | Sentinelbrand') });

  // When
  const { index } = buildIndex(directory, options({ site }));

  // Then
  assert.equal(index.title, 'Sentinelbrand');
  assert.equal(index.sections[0]!.entries[0]!.title, 'How it works');
});
