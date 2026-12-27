// The dashboard screenshots' checks: only a captured, current and placed image may be shown.
import assert from 'node:assert/strict';
import { mkdirSync, mkdtempSync, rmSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import path from 'node:path';
import { afterEach, beforeEach, test } from 'node:test';
import { screenshots } from '../src/config/screenshots.ts';
import { consoleTour } from '../src/content/console-tour.ts';
import { brandHash, capturedWords, captionOf, imagesIn, publishedImages, screenshotProblems, type Manifest } from '../src/content/screenshots.ts';
import { driftProblems, offProblems, onProblems } from '../scripts/check-screenshots.ts';
import { fixtureCaptures } from '../scripts/screenshots-test.ts';

const BRAND = 'b'.repeat(64);
let directory: string;
let manifest: Manifest;
let images: Record<string, Buffer>;

beforeEach(() => {
  ({ manifest, images } = fixtureCaptures(BRAND));
  directory = mkdtempSync(path.join(tmpdir(), 'screenshots-'));
  for (const [file, bytes] of Object.entries(images)) writeFileSync(path.join(directory, file), bytes);
});
afterEach(() => rmSync(directory, { recursive: true }));

const problems = (placements: Parameters<typeof screenshotProblems>[1] = consoleTour.screens) => screenshotProblems(manifest, placements, BRAND, directory);
const built = () => Object.fromEntries(publishedImages(manifest, consoleTour.screens).map((image) => [image.path, images[image.file]!]));

// ==================== THE SWITCH ====================

test('givenRepository_whenSwitchRead_thenOffWithoutImagesOrWords', () => {
  // The change that publishes the captures turns this test around, with the images it commits.
  assert.equal(screenshots.enabled, false);
  assert.deepEqual(imagesIn(), []);
  assert.deepEqual(capturedWords(), []);
});

test('givenSwitchedOff_whenAnImageIsBuiltOrCommitted_thenFails', () => {
  assert.deepEqual(offProblems({}, []), []);
  assert.equal(offProblems({ '/screenshots/x.png': Buffer.alloc(0) }, ['x.png']).length, 2);
});

// ==================== BEFORE THE BUILD ====================

test('givenCapturedImages_whenChecked_thenNoProblem', () => {
  assert.deepEqual(problems(), []);
});

test('givenEditedImage_whenBuilt_thenHashMismatchFails', () => {
  const [file] = Object.keys(images);
  writeFileSync(path.join(directory, file!), Buffer.concat([images[file!]!, Buffer.from('x')]));
  assert.deepEqual(problems(), [`${file} is not the captured image (its SHA-256 differs from the manifest's)`]);
});

test('givenScreenshotWithoutManifestEntry_whenBuilt_thenFails', () => {
  assert.equal(problems([{ id: 'drawn', callouts: [] }]).filter((problem) => problem.startsWith('drawn: no ')).length, 4);
  writeFileSync(path.join(directory, 'drawn.png'), images[Object.keys(images)[0]!]!);
  assert.deepEqual(problems(), ['drawn.png is not in the manifest']);
});

test('givenRegistryHashChanged_whenBuilt_thenStaleScreenshotsFail', () => {
  assert.match(screenshotProblems(manifest, consoleTour.screens, 'c'.repeat(64), directory).join(), /^the brand registry changed after the capture/);
});

test('givenMissingCalloutAnchor_whenBuilt_thenFails', () => {
  assert.deepEqual(problems([{ id: 'deliveries', callouts: [{ anchor: 'nowhere' }] }]),
    ['deliveries: the dark capture measured no anchor "nowhere"', 'deliveries: the light capture measured no anchor "nowhere"']);
});

test('givenTooManyCallouts_whenBuilt_thenFails', () => {
  const callouts = Array.from({ length: 4 }, () => ({ anchor: 'retry' }));
  assert.deepEqual(problems([{ id: 'deliveries', callouts }]), ['deliveries: more than 3 callouts']);
});

test('givenRegistryOutputs_whenHashed_thenTheNameModuleAndTheTokensBothCount', () => {
  const repository = path.join(directory, 'repository');
  const files = ['frontend/src/lib/brand.ts', 'frontend/src/styles/tokens.generated.css'].map((file) => path.join(repository, file));
  for (const file of files) {
    mkdirSync(path.dirname(file), { recursive: true });
    writeFileSync(file, 'before');
  }
  const seen = new Set([brandHash(repository)]);
  for (const file of files) {
    writeFileSync(file, 'after');
    seen.add(brandHash(repository));
  }
  assert.equal(seen.size, 3);
});

test('givenImagesOfAnotherName_whenBuiltUnderTheCurrentRegistry_thenFails', () => {
  // A capture of an old dashboard image, whose manifest the current checkout wrote.
  manifest.captures[0]!.title = 'Deliveries · Oldname';
  assert.deepEqual(problems(), [`${manifest.captures[0]!.id}: the dark desktop capture shows another product name ("Deliveries · Oldname")`]);
});

// ==================== CAPTIONS ====================

test('givenRelease_whenCaptioned_thenSyntheticDataReleaseAndDateNamed', () => {
  assert.match(captionOf({ ...manifest, release: 'v1.2.3', capturedOn: '2026-12-27' }), /^Synthetic data\. Captured from \S+ v1\.2\.3 on 27 December 2026\.$/);
});

test('givenAcceleratedSchedule_whenCaptioned_thenDisclosureRendered', () => {
  assert.match(captionOf({ ...manifest, acceleratedRetries: true }), / Retry timing accelerated for the capture\.$/);
});

// ==================== THE BUILT SITE ====================

test('givenBuiltSite_whenItHoldsExactlyThePlacedImages_thenNoProblem', () => {
  assert.deepEqual(onProblems(built(), manifest), []);
});

test('givenBuiltSite_whenAnImageIsForeignChangedOrMissing_thenEachFails', () => {
  const files = built();
  const [first, second] = Object.keys(files);
  delete files[first!];
  files[second!] = images[Object.keys(images).at(-1)!]!;
  files['/_astro/drawn.png'] = files[second!]!;
  assert.deepEqual(onProblems(files, manifest).map((problem) => problem.replace(/^.*?: /, '')).sort(),
    ['missing from the build', "not an image of the manifest's placed screens", 'not the captured image']);
});

test('givenUnreleasedDashboard_whenBuilt_thenFailsUnlessALocalTestAllowsIt', () => {
  assert.equal(onProblems(built(), { ...manifest, release: null }).length, 1);
  assert.deepEqual(onProblems(built(), { ...manifest, release: null }, true), []);
});

// ==================== DRIFT ====================

test('givenNewCapture_whenComparedWithTheCommittedOne_thenOnlyRealChangesReported', () => {
  assert.deepEqual(driftProblems(manifest, { ...manifest, capturedOn: '2027-01-01' }), []);
  const [first, ...rest] = manifest.captures;
  assert.match(driftProblems(manifest, { ...manifest, captures: [{ ...first!, outline: 'f'.repeat(64) }, ...rest] }).join(), /content changed$/);
  assert.match(driftProblems(manifest, { ...manifest, captures: rest }).join(), /no longer captured$/);
  assert.match(driftProblems(manifest, { ...manifest, brandHash: 'c'.repeat(64) }).join(), /name or design tokens changed$/);
});
