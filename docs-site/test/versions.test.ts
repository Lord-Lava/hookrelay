// Unit tests of scripts/assemble-versions.ts (Sections 5.8 and 8.3, step DD.4): which older versions
// are kept, how their artefacts are checked, and the combined tree with one release.json per version.
import assert from 'node:assert/strict';
import { mkdirSync, readFileSync, rmSync, symlinkSync, writeFileSync } from 'node:fs';
import path from 'node:path';
import { describe, test } from 'node:test';
import { artefactName, assemble, checkCombined, forbiddenFiles, keptFromServed, main, MAX_MANIFEST_BYTES, packTree, parseVersionsManifest, select, servedManifest, unpackChecked, type VersionsManifest } from '../scripts/assemble-versions.ts';
import { pack, sha256, treeEntries } from '../scripts/lib/tar.ts';
import { tree } from './support.ts';

const COMMIT_NEW = 'a'.repeat(40);
const COMMIT_OLD = 'b'.repeat(40);
const LATEST_HEADERS = "/*\n  Content-Security-Policy: default-src 'none'; script-src 'self' 'sha256-NEW'\n  X-Frame-Options: DENY\n"
  + '/_astro/*\n  ! Cache-Control\n  Cache-Control: public, max-age=31536000, immutable\n';
const OLD_HEADERS = "/*\n  Content-Security-Policy: default-src 'none'; script-src 'self' 'sha256-OLD'\n  X-Robots-Tag: noindex\n";

function release(tag: string, commit: string, archive: boolean): string {
  const prefix = archive ? `/v${tag.slice(1).split('.').slice(0, 2).join('.')}` : '';
  return JSON.stringify({ tag, commit, buildDate: '2026-12-14T10:00:00Z', preview: false, archive, prefix });
}

/** The built trees of v0.4.0 (latest and its archived copy) and the artefact of v0.3.2 with its records. */
function fixtures(change: { oldRelease?: string; recorded?: string; served?: VersionsManifest | null } = {}) {
  const latest = tree({ 'index.html': '<p>new</p>', 'release.json': release('v0.4.0', COMMIT_NEW, false), _headers: LATEST_HEADERS, 'robots.txt': 'x' });
  const archive = tree({ 'index.html': '<p>new archived</p>', 'release.json': release('v0.4.0', COMMIT_NEW, true), _headers: OLD_HEADERS });
  const oldTree = tree({ 'index.html': '<p>old</p>', 'api/index.html': '<p>api</p>', 'release.json': change.oldRelease ?? release('v0.3.2', COMMIT_OLD, true),
    _headers: OLD_HEADERS });
  const artefact = pack(treeEntries(oldTree));
  const older = tree({});
  writeFileSync(path.join(older, artefactName('v0.3.2')), artefact);
  writeFileSync(path.join(older, `${artefactName('v0.3.2')}.sha256`), `${change.recorded ?? sha256(artefact)}  ${artefactName('v0.3.2')}\n`);
  const served: VersionsManifest = { latest: { tag: 'v0.3.2', commit: COMMIT_OLD, prefix: '/', artefact: { file: artefactName('v0.3.2'), sha256: sha256(artefact) } }, versions: [] };
  const manifest = path.join(tree({}), 'versions.json');
  writeFileSync(manifest, JSON.stringify(change.served === undefined ? served : change.served));
  const out = path.join(tree({}), 'site');
  return { latest, archive, older, manifest, out, artefact: path.join(tree({}), artefactName('v0.4.0')), oldSha: sha256(artefact),
    servedPath: change.served === null ? undefined : manifest };
}

describe('documentation versions', () => {
  // ==================== WHICH VERSIONS ARE KEPT ====================

  test('givenAvailableArtefacts_whenSelected_thenNewestPatchOfTheTwoPreviousMinorLines', () => {
    const available = ['v0.1.9', 'v0.2.3', 'v0.2.4', 'v0.3.0', 'v0.3.2', 'v0.4.0', 'v0.4.1'];
    assert.deepEqual(select('v0.4.1', available), ['v0.3.2', 'v0.2.4']);
    assert.deepEqual(select('v0.3.2', available), ['v0.2.4', 'v0.1.9']);
    assert.deepEqual(select('v0.3.2', []), []);
  });

  // ==================== THE COMBINED TREE ====================

  test('givenLatestAndAKeptOlderVersion_whenAssembled_thenOneReleaseJsonPerVersionNamingItsTagAndCommit', () => {
    // Given
    const input = fixtures();

    // When
    const { problems, manifest } = assemble({ latest: input.latest, archive: input.archive, older: input.older,
      servedManifest: input.servedPath, out: input.out, artefact: input.artefact });

    // Then: acceptance criterion 4 of DD.4
    assert.deepEqual(problems, []);
    const root = JSON.parse(readFileSync(path.join(input.out, 'release.json'), 'utf8'));
    const old = JSON.parse(readFileSync(path.join(input.out, 'v0.3', 'release.json'), 'utf8'));
    assert.deepEqual([root.tag, root.commit, old.tag, old.commit], ['v0.4.0', COMMIT_NEW, 'v0.3.2', COMMIT_OLD]);
    assert.equal(readFileSync(path.join(input.out, 'v0.3', 'api', 'index.html'), 'utf8'), '<p>api</p>');
    assert.throws(() => readFileSync(path.join(input.out, 'v0.3', '_headers')), /ENOENT/);
    // latest's own artefact is packed and recorded for the next deployment
    assert.equal(manifest!.latest.artefact.sha256, sha256(readFileSync(input.artefact)));
    assert.deepEqual(manifest!.versions.map((entry) => [entry.tag, entry.prefix, entry.artefact.sha256]), [['v0.3.2', '/v0.3/', input.oldSha]]);
    // the older version keeps its own policy and is noindex
    const headers = readFileSync(path.join(input.out, '_headers'), 'utf8');
    assert.match(headers, /\/v0\.3\/\*\n {2}! Content-Security-Policy\n {2}! X-Robots-Tag\n {2}Content-Security-Policy: default-src 'none'; script-src 'self' 'sha256-OLD'\n {2}X-Robots-Tag: noindex\n/);
    assert.ok(headers.startsWith(LATEST_HEADERS.trimEnd()));
  });

  test('givenFirstDeploymentWithoutOlderVersions_whenAssembled_thenOnlyLatest', () => {
    // Given: nothing to keep and no served manifest
    const input = fixtures({ served: null });

    // When
    const { problems, manifest } = assemble({ latest: input.latest, archive: input.archive, out: input.out, artefact: input.artefact });

    // Then
    assert.deepEqual(problems, []);
    assert.deepEqual(manifest!.versions, []);
    assert.equal(readFileSync(path.join(input.out, '_headers'), 'utf8'), LATEST_HEADERS);
  });

  // ==================== ARTEFACT CHECKS ====================

  test('givenArtefactNotMatchingItsTwoRecords_whenAssembled_thenRefusedAndNothingWritten', () => {
    const cases: [string, ReturnType<typeof fixtures>, RegExp][] = [
      ['a wrong .sha256 file', fixtures({ recorded: '0'.repeat(64) }), /differs from its \.sha256 file/],
      ['another hash in the served manifest', fixtures({ served: { latest: { tag: 'v0.3.2', commit: COMMIT_OLD, prefix: '/',
        artefact: { file: artefactName('v0.3.2'), sha256: 'f'.repeat(64) } }, versions: [] } }), /differs from the served versions\.json/],
      ['no served manifest', fixtures({ served: null }), /no served versions\.json/],
      ['the artefact of another release', fixtures({ oldRelease: release('v0.2.9', COMMIT_OLD, true) }), /does not name the archived copy of v0\.3\.2/],
      ['a root build instead of an archived copy', fixtures({ oldRelease: release('v0.3.2', COMMIT_OLD, false) }), /does not name the archived copy/],
    ];
    for (const [name, input, error] of cases) {
      // When
      const { problems } = assemble({ latest: input.latest, archive: input.archive, older: input.older,
        servedManifest: input.servedPath, out: input.out, artefact: input.artefact });

      // Then
      assert.ok(problems.some((problem) => error.test(problem)), `${name}: ${problems.join('\n')}`);
      assert.throws(() => readFileSync(path.join(input.out, 'release.json')), /ENOENT/, name);
    }
  });

  test('givenArchiveOfAnotherBuildOrAnOlderVersionOfTheSameLine_whenAssembled_thenRefused', () => {
    // Given: an archived copy from another docs commit, and an artefact of the latest's own line
    const input = fixtures();
    writeFileSync(path.join(input.archive, 'release.json'), release('v0.4.0', COMMIT_OLD, true));
    const sameLine = fixtures();
    writeFileSync(path.join(sameLine.latest, 'release.json'), release('v0.3.5', COMMIT_NEW, false));
    writeFileSync(path.join(sameLine.archive, 'release.json'), release('v0.3.5', COMMIT_NEW, true));

    // Then
    assert.deepEqual(assemble({ latest: input.latest, archive: input.archive, out: input.out, artefact: input.artefact }).problems,
      ['versions: --archive is not the archived copy of v0.4.0 from the same docs commit']);
    assert.deepEqual(assemble({ latest: sameLine.latest, archive: sameLine.archive, older: sameLine.older, servedManifest: sameLine.servedPath,
      out: sameLine.out, artefact: sameLine.artefact }).problems, ['versions: v0.3.2 is not an earlier minor line than v0.3.5']);
  });

  test('givenCombinedTreeMissingAVersionsReleaseJsonOrItsRule_whenChecked_thenFails', () => {
    // Given: a correct combined tree, then broken twice
    const input = fixtures();
    assemble({ latest: input.latest, archive: input.archive, older: input.older, servedManifest: input.servedPath, out: input.out, artefact: input.artefact });
    writeFileSync(path.join(input.out, 'v0.3', 'release.json'), release('v0.3.1', COMMIT_OLD, true));
    writeFileSync(path.join(input.out, '_headers'), LATEST_HEADERS);

    // When
    const problems = checkCombined(input.out);

    // Then
    assert.deepEqual(problems, ['versions: /v0.3/release.json does not name v0.3.2 and its docs commit',
      "versions: _headers has no rule /v0.3/* that sets that version's policy and noindex"]);
  });

  // ==================== SERVER CODE AND THE UPLOADED TAR ====================

  test('givenTreeWithServerCodeOrConfiguration_whenChecked_thenEachRefused', () => {
    // Given: every file that would make Cloudflare Pages run code or read a configuration (Section 8.6)
    const directory = tree({ 'index.html': '<p>x</p>', '_worker.js': '', '_routes.json': '{}', 'functions/api.js': '',
      'wrangler.toml': '', 'v0.3/wrangler.json': '{}', 'v0.3/.npmrc': '', 'v0.3/_worker.js/index.js': '', '_redirects': '/a https://x.example 302' });

    // When
    const found = forbiddenFiles(directory);

    // Then
    assert.deepEqual(found, ['_redirects', '_routes.json', '_worker.js', 'functions/', 'v0.3/.npmrc', 'v0.3/_worker.js/', 'v0.3/wrangler.json', 'wrangler.toml']);
  });

  test('givenTreeWithASymbolicLinkOrServerCode_whenPacked_thenRefusedOtherwiseHashed', () => {
    // Given
    const clean = tree({ 'index.html': '<p>x</p>' });
    const withWorker = tree({ 'index.html': '<p>x</p>', '_worker.js': '' });
    const withLink = tree({ 'index.html': '<p>x</p>' });
    mkdirSync(path.join(withLink, 'sub'));
    symlinkSync('../index.html', path.join(withLink, 'sub', 'link.html'));
    const out = (name: string) => path.join(tree({}), name);

    // When
    const packed = packTree(clean, out('site.tar'));

    // Then
    assert.equal(packed.sha256, sha256(readFileSync(packed.file)));
    assert.equal(readFileSync(`${packed.file}.sha256`, 'utf8'), `${packed.sha256}  site.tar\n`);
    assert.throws(() => packTree(withWorker, out('w.tar')), /refuses _worker\.js/);
    assert.throws(() => packTree(withLink, out('l.tar')), /neither a regular file nor a directory/);
  });

  // ==================== REVIEW FIXES (DD.4 review M6) ====================

  test('givenServedDeploymentKeepingAnOlderLine_whenAssembledWithoutItsArtefact_thenRefused', () => {
    // Given: production serves v0.3.2 as latest, so a v0.4.0 build must keep it under /v0.3/
    const input = fixtures();

    // When: no --older is given
    const { problems } = assemble({ latest: input.latest, archive: input.archive, servedManifest: input.servedPath, out: input.out, artefact: input.artefact });

    // Then
    assert.deepEqual(problems, ['versions: the served deployment keeps v0.3.2, so this build must keep it too; its artefact is missing']);
  });

  test('givenOlderArtefactTheServedDeploymentDoesNotSelect_whenAssembled_thenRefused', () => {
    // Given: production keeps v0.3.2 under /v0.3/ (it is the newest of its line), but v0.3.1's artefact is offered
    const input = fixtures({ oldRelease: release('v0.3.1', COMMIT_OLD, true) });
    const wrong = path.join(input.older, artefactName('v0.3.1'));
    writeFileSync(wrong, readFileSync(path.join(input.older, artefactName('v0.3.2'))));
    writeFileSync(`${wrong}.sha256`, readFileSync(path.join(input.older, `${artefactName('v0.3.2')}.sha256`)));
    for (const name of [artefactName('v0.3.2'), `${artefactName('v0.3.2')}.sha256`]) rmSync(path.join(input.older, name));

    // When
    const { problems } = assemble({ latest: input.latest, archive: input.archive, older: input.older, servedManifest: input.servedPath, out: input.out, artefact: input.artefact });

    // Then
    assert.ok(problems.includes('versions: the older versions must be exactly [v0.3.2] (from the served versions.json), got [v0.3.1]'), problems.join('\n'));
  });

  test('givenReleaseOlderThanTheServedLatest_whenAssembled_thenRefused', () => {
    // Given: production serves v0.5.0, and a backport v0.4.0 would replace it at the root
    const input = fixtures({ served: { latest: { tag: 'v0.5.0', commit: COMMIT_OLD, prefix: '/', artefact: { file: artefactName('v0.5.0'), sha256: 'e'.repeat(64) } }, versions: [] } });

    // When
    const { problems } = assemble({ latest: input.latest, archive: input.archive, servedManifest: input.servedPath, out: input.out, artefact: input.artefact });

    // Then
    assert.deepEqual(problems, ['versions: v0.4.0 is older than the served latest release v0.5.0; a backport never replaces the latest documentation']);
  });

  // ==================== THE SERVED MANIFEST AND THE DEPLOY'S UNPACKING (DD.5) ====================

  test('givenPagesDevAnswers_whenServedManifestRead_thenOnlyADirectAnswerOrARedirectToTheDocsHost', async () => {
    const manifest = { latest: { tag: 'v0.3.3', commit: COMMIT_OLD, prefix: '/', artefact: { file: artefactName('v0.3.3'), sha256: 'e'.repeat(64) } }, versions: [] };
    const pages = 'https://project.pages.dev';
    const docs = 'https://docs.example.org';
    const answer = (status: number, body = '', location?: string) => ({ status, body: Buffer.from(body),
      headers: new Map(location === undefined ? [] : [['location', [location]]]) });
    const served = (routes: Record<string, ReturnType<typeof answer>>) => servedManifest(pages, docs, async (url) => {
      const response = routes[url];
      if (response === undefined) throw new Error(`unexpected request ${url}`);
      return response;
    });

    // Then
    assert.deepEqual(await served({ [`${pages}/versions.json`]: answer(200, JSON.stringify(manifest)) }), manifest);
    assert.deepEqual(await served({ [`${pages}/versions.json`]: answer(301, '', `${docs}/versions.json`),
      [`${docs}/versions.json`]: answer(200, JSON.stringify(manifest)) }), manifest);
    assert.equal(await served({ [`${pages}/versions.json`]: answer(404) }), null);
    await assert.rejects(served({ [`${pages}/versions.json`]: answer(301, '', 'https://evil.example/versions.json') }), /redirects to https:\/\/evil\.example/);
    await assert.rejects(served({ [`${pages}/versions.json`]: answer(500) }), /answers 500/);
  });

  test('givenServedManifest_whenOlderVersionsSelected_thenTheLinesItServesAndNeverTheReleaseLine', async () => {
    // Given: production serves v0.4.1 as latest with v0.3.2 and v0.2.4 under their prefixes
    const entry = (tag: string, prefix: string) => ({ tag, commit: COMMIT_OLD, prefix, artefact: { file: artefactName(tag), sha256: 'e'.repeat(64) } });
    const served: VersionsManifest = { latest: entry('v0.4.1', '/'), versions: [entry('v0.3.2', '/v0.3/'), entry('v0.2.4', '/v0.2/')] };
    const file = path.join(tree({}), 'served.json');
    writeFileSync(file, JSON.stringify(served));

    // Then: a minor release keeps v0.4.1 and v0.3.2, a patch release of the served line keeps the served older lines
    assert.deepEqual(keptFromServed('v0.5.0', served), ['v0.4.1', 'v0.3.2']);
    assert.deepEqual(keptFromServed('v0.4.2', served), ['v0.3.2', 'v0.2.4']);
    assert.equal(await main(['select', '--release', 'v0.5.0', '--served-manifest', file, '--available', 'v0.1.0']), 1);
    assert.equal(await main(['select', '--release', 'v0.5.0']), 1);
  });

  // ==================== THE SERVED MANIFEST IS PARSED STRICTLY (CODEQL js/http-to-file-access) ====================

  const entry = (tag: string, prefix: string, change: Record<string, unknown> = {}) => ({ tag, commit: COMMIT_OLD, prefix,
    artefact: { file: artefactName(tag), sha256: 'e'.repeat(64) }, ...change });
  const valid = () => ({ latest: entry('v0.4.1', '/'), versions: [entry('v0.3.2', '/v0.3/'), entry('v0.2.4', '/v0.2/')] });
  const refusal = (manifest: unknown) => {
    try {
      parseVersionsManifest(Buffer.from(JSON.stringify(manifest)), 'served.json');
    } catch (error) {
      return (error as Error).message;
    }
    return 'accepted';
  };

  test('givenValidServedManifest_whenParsed_thenAFreshCopyWithOnlyItsKnownFields', () => {
    // Given
    const manifest = valid();

    // When
    const parsed = parseVersionsManifest(Buffer.from(JSON.stringify(manifest)), 'served.json');

    // Then: the same values, in a new object of exactly the known fields
    assert.deepEqual(parsed, manifest);
    assert.deepEqual(Object.keys(parsed.latest), ['tag', 'commit', 'prefix', 'artefact']);
    assert.deepEqual(parseVersionsManifest(Buffer.from(JSON.stringify({ latest: entry('v0.3.2', '/', { commit: null }), versions: [] })), 'served.json').latest.commit, null);
  });

  test('givenServedManifestWithAnOversizedOrNonJsonBody_whenParsed_thenRefused', () => {
    // Given: a body above the cap (even if it were valid JSON), and text that is not JSON
    const oversized = Buffer.from(JSON.stringify({ ...valid(), padding: ' '.repeat(MAX_MANIFEST_BYTES) }));

    // When / Then
    assert.throws(() => parseVersionsManifest(oversized, 'served.json'), /served\.json has \d+ bytes, at most 65536/);
    assert.throws(() => parseVersionsManifest(Buffer.from('{"latest":'), 'served.json'), /served\.json is not JSON/);
  });

  test('givenServedManifestWithUnknownOrMissingKeys_whenParsed_thenRefused', () => {
    const cases: [string, unknown, RegExp][] = [
      ['an array', [valid()], /served\.json must be an object with exactly latest and versions/],
      ['an unknown top-level key', { ...valid(), note: 'x' }, /must be an object with exactly latest and versions/],
      ['no versions', { latest: valid().latest }, /must be an object with exactly latest and versions/],
      ['no latest', { versions: [], other: 1 }, /must be an object with exactly latest and versions/],
      ['an own __proto__ key', JSON.parse('{"latest":null,"versions":[],"__proto__":{}}'), /must be an object with exactly latest and versions/],
      ['latest null', { ...valid(), latest: null }, /latest must be an object with exactly tag, commit, prefix and artefact/],
      ['latest a string', { ...valid(), latest: 'v0.4.1' }, /latest must be an object with exactly tag, commit, prefix and artefact/],
      ['an artefact that is null', { ...valid(), latest: entry('v0.4.1', '/', { artefact: null }) }, /latest\.artefact must be an object with exactly file and sha256/],
      ['versions not an array', { ...valid(), versions: {} }, /versions must be an array/],
      ['an unknown key in an entry', { ...valid(), latest: entry('v0.4.1', '/', { extra: 1 }) }, /latest must be an object with exactly tag, commit, prefix and artefact/],
      ['an entry without its commit', { ...valid(), versions: [{ tag: 'v0.3.2', prefix: '/v0.3/', artefact: { file: artefactName('v0.3.2'), sha256: 'e'.repeat(64) } }] }, /versions\[0\] must be an object with exactly tag, commit, prefix and artefact/],
      ['an unknown key in an artefact', { ...valid(), latest: entry('v0.4.1', '/', { artefact: { file: artefactName('v0.4.1'), sha256: 'e'.repeat(64), url: 'x' } }) }, /latest\.artefact must be an object with exactly file and sha256/],
    ];
    for (const [name, manifest, error] of cases) assert.match(refusal(manifest), error, name);
  });

  test('givenServedManifestWithAnInvalidEntryValue_whenParsed_thenRefused', () => {
    const cases: [string, unknown, RegExp][] = [
      ['a tag that is not vX.Y.Z', { ...valid(), latest: entry('v0.4.1', '/', { tag: 'v0.4' }) }, /latest\.tag is not a release tag vX\.Y\.Z/],
      ['a tag with a trailing newline', { ...valid(), latest: entry('v0.4.1', '/', { tag: 'v0.4.1\n' }) }, /latest\.tag is not a release tag vX\.Y\.Z/],
      ['a tag of another type', { ...valid(), latest: entry('v0.4.1', '/', { tag: 41 }) }, /latest\.tag is not a release tag vX\.Y\.Z/],
      ['a short commit', { ...valid(), latest: entry('v0.4.1', '/', { commit: 'abc' }) }, /latest\.commit is neither null nor a 40-character commit SHA/],
      ['an upper-case commit', { ...valid(), latest: entry('v0.4.1', '/', { commit: 'A'.repeat(40) }) }, /latest\.commit is neither null nor a 40-character commit SHA/],
      ['a numeric commit', { ...valid(), latest: entry('v0.4.1', '/', { commit: 1 }) }, /latest\.commit is neither null nor a 40-character commit SHA/],
      ['latest under a version prefix', { ...valid(), latest: entry('v0.4.1', '/v0.4/') }, /latest\.prefix must be \//],
      ['an older version under another prefix', { ...valid(), versions: [entry('v0.3.2', '/v0.2/')] }, /versions\[0\]\.prefix must be \/v0\.3\//],
      ['an older version under a path outside its tree', { ...valid(), versions: [entry('v0.3.2', '/../v0.3/')] }, /versions\[0\]\.prefix must be \/v0\.3\//],
      ['an artefact of another tag', { ...valid(), latest: entry('v0.4.1', '/', { artefact: { file: artefactName('v0.4.0'), sha256: 'e'.repeat(64) } }) }, /latest\.artefact\.file must be docs-site-v0\.4\.1\.tar/],
      ['a SHA-256 that is not 64 hex characters', { ...valid(), latest: entry('v0.4.1', '/', { artefact: { file: artefactName('v0.4.1'), sha256: 'e'.repeat(63) } }) }, /latest\.artefact\.sha256 is not a SHA-256/],
      ['an upper-case SHA-256', { ...valid(), latest: entry('v0.4.1', '/', { artefact: { file: artefactName('v0.4.1'), sha256: 'E'.repeat(64) } }) }, /latest\.artefact\.sha256 is not a SHA-256/],
      ['a numeric SHA-256', { ...valid(), latest: entry('v0.4.1', '/', { artefact: { file: artefactName('v0.4.1'), sha256: 7 } }) }, /latest\.artefact\.sha256 is not a SHA-256/],
    ];
    for (const [name, manifest, error] of cases) assert.match(refusal(manifest), error, name);
  });

  test('givenServedManifestWithTooManyDuplicateOrNewerLines_whenParsed_thenRefused', () => {
    const cases: [string, unknown, RegExp][] = [
      ['more older versions than are kept', { ...valid(), versions: [entry('v0.3.2', '/v0.3/'), entry('v0.2.4', '/v0.2/'), entry('v0.1.9', '/v0.1/')] }, /versions has 3 entries, at most 2/],
      ['two versions of one line', { ...valid(), versions: [entry('v0.3.2', '/v0.3/'), entry('v0.3.1', '/v0.3/')] }, /names the line 0\.3 twice/],
      ['an older version of the latest line', { ...valid(), versions: [entry('v0.4.0', '/v0.4/')] }, /names the line 0\.4 twice/],
      ['an older version newer than latest', { ...valid(), versions: [entry('v0.5.0', '/v0.5/')] }, /versions\[0\] \(v0\.5\.0\) is not older than latest \(v0\.4\.1\)/],
    ];
    for (const [name, manifest, error] of cases) assert.match(refusal(manifest), error, name);
  });

  test('givenInvalidServedManifest_whenReadFromPagesDevOrFromAFile_thenRefused', async () => {
    // Given: a served body with an unknown key, and the same as the --served-manifest file
    const body = JSON.stringify({ ...valid(), note: 'x' });
    const file = path.join(tree({}), 'served.json');
    writeFileSync(file, body);
    const input = fixtures();
    writeFileSync(input.manifest, body);

    // Then
    await assert.rejects(servedManifest('https://project.pages.dev', 'https://docs.example.org',
      async () => ({ status: 200, headers: new Map(), body: Buffer.from(body) })), /must be an object with exactly latest and versions/);
    assert.equal(await main(['select', '--release', 'v0.5.0', '--served-manifest', file]), 1);
    const { problems } = assemble({ latest: input.latest, archive: input.archive, older: input.older, servedManifest: input.servedPath, out: input.out, artefact: input.artefact });
    assert.ok(problems.some((problem) => /must be an object with exactly latest and versions/.test(problem)), problems.join('\n'));
    assert.throws(() => readFileSync(path.join(input.out, 'release.json')), /ENOENT/);
  });

  test('givenUploadTar_whenUnpackedChecked_thenRefusesAnotherHashOrServerCode', () => {
    // Given
    const clean = packTree(tree({ 'index.html': '<p>x</p>' }), path.join(tree({}), 'docs-dist.tar'));
    const worker = path.join(tree({}), 'worker.tar');
    writeFileSync(worker, pack([{ path: '_worker.js', type: 'file', data: Buffer.from('export default {}') }]));

    // Then
    const out = path.join(tree({}), 'site');
    unpackChecked(clean.file, clean.sha256, out);
    assert.equal(readFileSync(path.join(out, 'index.html'), 'utf8'), '<p>x</p>');
    assert.throws(() => unpackChecked(clean.file, '0'.repeat(64), path.join(tree({}), 'a')), /SHA-256/);
    assert.throws(() => unpackChecked(worker, sha256(readFileSync(worker)), path.join(tree({}), 'b')), /_worker\.js/);
  });
});

