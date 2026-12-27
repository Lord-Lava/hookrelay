// The gate of the dashboard screenshots (README, "Dashboard screenshots"). Switched off, neither the
// built site nor screenshots/ may hold an image or a manifest. Switched on, the built site holds exactly
// the images of the placed screens, each the captured one, of a released dashboard, under the current
// brand and without metadata. Any other image fails in both states, except the Open Graph image.
// Usage (from marketing-site/, after the build):
//   node scripts/check-screenshots.ts [--dist dist] [--allow-unreleased]   the gate; the option is for local tests
//   node scripts/check-screenshots.ts --drift DIR                          compares a new capture run with the committed one
import { createHash } from 'node:crypto';
import { existsSync, readFileSync } from 'node:fs';
import path from 'node:path';
import { parseArgs } from 'node:util';
import { pngProblems } from '../../docs-site/scripts/lib/png.ts';
import { screenshots } from '../src/config/screenshots.ts';
import { openGraph } from '../src/config/site.ts';
import { consoleTour } from '../src/content/console-tour.ts';
import { brandHash, imagesIn, loadManifest, publishedImages, screenshotProblems, type Manifest } from '../src/content/screenshots.ts';
import { distFiles, report } from './lib/dist.ts';

/** The images of a built site besides the Open Graph image, with their bytes. */
export function builtImages(dist: string): Record<string, Buffer> {
  return Object.fromEntries(distFiles(dist).filter((file) => /\.(?:png|jpe?g|webp|avif|gif)$/i.test(file) && file !== openGraph.image)
    .map((file) => [file, readFileSync(path.join(dist, file))]));
}

export function offProblems(built: Readonly<Record<string, Buffer>>, committed: readonly string[]): string[] {
  return [
    ...Object.keys(built).map((file) => `${file}: an image in the build while the screenshots are switched off`),
    ...committed.map((file) => `screenshots/${file}: committed while the screenshots are switched off`),
  ];
}

export function onProblems(built: Readonly<Record<string, Buffer>>, manifest: Manifest, allowUnreleased = false): string[] {
  const problems = manifest.release === null && !allowUnreleased ? ['the captures show no release: capture them from a release tag'] : [];
  const expected = new Map(publishedImages(manifest, consoleTour.screens).map((image) => [image.path, image.sha256]));
  for (const [file, bytes] of Object.entries(built)) {
    if (!expected.has(file)) problems.push(`${file}: not an image of the manifest's placed screens`);
    else if (createHash('sha256').update(bytes).digest('hex') !== expected.get(file)) problems.push(`${file}: not the captured image`);
    problems.push(...pngProblems(bytes).map((problem) => `${file} ${problem.message}`));
  }
  for (const file of expected.keys()) if (built[file] === undefined) problems.push(`${file}: missing from the build`);
  return problems;
}

/**
 * What changed on the screens since the committed capture. Identifiers and durations differ on every
 * run, so not the pixels but the page's outline without them and its size are compared, and the hash of the
 * dashboard's name and design tokens. Any other style change is not seen: compare the images by eye.
 */
export function driftProblems(committed: Manifest, current: Manifest): string[] {
  const problems = committed.brandHash === current.brandHash ? [] : ['the dashboard\'s name or design tokens changed'];
  if (committed.seedVersion !== current.seedVersion) problems.push('the seeded data changed');
  const key = (capture: Manifest['captures'][number]) => `${capture.id} (${capture.theme}, ${capture.viewport})`;
  const before = new Map(committed.captures.map((capture) => [key(capture), capture]));
  for (const capture of current.captures) {
    const old = before.get(key(capture));
    before.delete(key(capture));
    if (old === undefined) problems.push(`${key(capture)}: not in the committed capture`);
    else if (old.outline !== capture.outline) problems.push(`${key(capture)}: the screen's content changed`);
    else if (old.width !== capture.width || old.height !== capture.height) problems.push(`${key(capture)}: the size changed`);
  }
  return [...problems, ...[...before.keys()].map((name) => `${name}: no longer captured`)];
}

if (import.meta.main) {
  const { values } = parseArgs({ options: { dist: { type: 'string', default: 'dist' }, 'allow-unreleased': { type: 'boolean', default: false }, drift: { type: 'string' } } });
  if (values.drift !== undefined) {
    if (!existsSync(path.resolve('screenshots', 'manifest.json'))) {
      console.log('check-screenshots: no capture is committed, so there is nothing to compare');
    } else {
      process.exitCode = report('check-screenshots --drift', driftProblems(loadManifest(), loadManifest(path.resolve(values.drift))));
    }
  } else {
    const built = builtImages(path.resolve(values.dist));
    const manifestFile = existsSync(path.resolve('screenshots', 'manifest.json')) ? ['manifest.json'] : [];
    process.exitCode = report('check-screenshots', screenshots.enabled
      ? [...screenshotProblems(loadManifest(), consoleTour.screens, brandHash()), ...onProblems(built, loadManifest(), values['allow-unreleased'])]
      : offProblems(built, [...imagesIn(), ...manifestFile]));
  }
}
