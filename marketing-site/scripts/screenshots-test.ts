// Builds a copy of the site with the dashboard screenshots switched on and runs every gate on it, so the
// switch is known to work while it is off (README, "Dashboard screenshots").
//
// Usage (from marketing-site/, after npm ci): node scripts/screenshots-test.ts [--captures DIR]
//
// Without --captures the images are plain stripes with the word "fixture" in every name: they stand for a
// capture's size and are never a drawn product screen. With --captures the copy shows a real capture
// run (build/screenshots/, for review on this machine only). Two broken copies must fail to build:
// one with an edited image and one captured under another brand. The good build stays in
// build/screenshots-on/marketing-site/dist for playwright.screenshots.config.ts.
import { spawnSync } from 'node:child_process';
import { createHash } from 'node:crypto';
import { cpSync, readFileSync, rmSync, writeFileSync } from 'node:fs';
import path from 'node:path';
import { crc32, deflateSync } from 'node:zlib';
import { parseArgs } from 'node:util';
import { brand } from '../src/config/site.ts';
import { consoleTour } from '../src/content/console-tour.ts';
import { brandHash, DENSITIES, imagesIn, THEMES, VIEWPORTS, type Capture, type Manifest } from '../src/content/screenshots.ts';
import { report } from './lib/dist.ts';
import { copySite, SITE } from './lib/site-copy.ts';

const SIZES = { desktop: { width: 1440, height: 900 }, mobile: { width: 390, height: 844 } } as const;

/** Sets the switch in a copy of the site. */
export function setScreenshots(copy: string, enabled: boolean): void {
  const file = path.join(copy, 'src', 'config', 'screenshots.ts');
  const source = readFileSync(file, 'utf8');
  const changed = source.replace(/= \{ enabled: (?:true|false) \};/, `= { enabled: ${enabled} };`);
  if (!changed.includes(`= { enabled: ${enabled} };`)) throw new Error('src/config/screenshots.ts has no switch');
  writeFileSync(file, changed);
}

function chunk(type: string, data: Buffer): Buffer {
  const body = Buffer.concat([Buffer.from(type, 'latin1'), data]);
  const length = Buffer.alloc(4);
  const crc = Buffer.alloc(4);
  length.writeUInt32BE(data.length);
  crc.writeUInt32BE(crc32(body));
  return Buffer.concat([length, body, crc]);
}

/** An 8-bit greyscale PNG of diagonal stripes. */
export function stripes(width: number, height: number, shade: number): Buffer {
  const header = Buffer.alloc(13);
  header.writeUInt32BE(width, 0);
  header.writeUInt32BE(height, 4);
  header[8] = 8;
  const pixels = Buffer.alloc((width + 1) * height);
  for (let y = 0; y < height; y += 1) {
    for (let x = 0; x < width; x += 1) pixels[y * (width + 1) + 1 + x] = (x + y) % 80 < 40 ? shade : shade + 24;
  }
  return Buffer.concat([Buffer.from([0x89, 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a]),
    chunk('IHDR', header), chunk('IDAT', deflateSync(pixels)), chunk('IEND', Buffer.alloc(0))]);
}

/** A manifest of fixture images for the placed screens, and the images' bytes by file name. */
export function fixtureCaptures(registry: string): { manifest: Manifest; images: Record<string, Buffer> } {
  const images: Record<string, Buffer> = {};
  const captures = consoleTour.screens.flatMap((screen) => THEMES.flatMap((theme) => VIEWPORTS.map((viewport): Capture => {
    const { width, height } = SIZES[viewport];
    const files = Object.fromEntries(DENSITIES.map((density, index) => {
      const file = `fixture-${screen.id}-${theme}-${viewport}-${density}.png`;
      const bytes = stripes(width * (index + 1), height * (index + 1), theme === 'dark' ? 32 : 208);
      images[file] = bytes;
      return [density, { file, width: width * (index + 1), height: height * (index + 1), bytes: bytes.length, sha256: createHash('sha256').update(bytes).digest('hex') }];
    })) as Capture['files'];
    // A phone's first screen shows only the first callout's element, as real captures may.
    const anchors = Object.fromEntries(screen.callouts.slice(0, viewport === 'mobile' ? 1 : undefined).map(({ anchor }, index) => [anchor, { x: 60, y: 120 * (index + 1), width: 200, height: 24 }]));
    return { id: screen.id, route: '/fixture', title: `Fixture · ${brand.productName}`, theme, viewport, width, height, anchors, outline: '0'.repeat(64), files };
  })));
  return {
    manifest: { seedVersion: 0, capturedOn: '2026-01-01', browser: 'fixture', dashboardCommit: '0'.repeat(40), release: 'v0.0.0', brandHash: registry, acceleratedRetries: false, captures },
    images,
  };
}

function build(copy: string): { status: number | null; output: string } {
  const { status, stdout, stderr } = spawnSync('npm', ['run', 'build'], { cwd: copy, encoding: 'utf8', env: { ...process.env, ASTRO_TELEMETRY_DISABLED: '1' } });
  return { status, output: `${stdout}${stderr}` };
}

if (import.meta.main) {
  const { values } = parseArgs({ options: { captures: { type: 'string' } } });
  const problems: string[] = [];
  const copy = copySite('screenshots-on', ['docs-site', 'frontend', 'backend', 'docs']);
  setScreenshots(copy, true);
  const directory = path.join(copy, 'screenshots');
  // The copy's own captures, once they are published, make room for these.
  for (const file of imagesIn(directory)) rmSync(path.join(directory, file));
  if (values.captures === undefined) {
    const { manifest, images } = fixtureCaptures(brandHash(path.join(SITE, '..')));
    for (const [file, bytes] of Object.entries(images)) writeFileSync(path.join(directory, file), bytes);
    writeFileSync(path.join(directory, 'manifest.json'), JSON.stringify(manifest));
  } else {
    cpSync(path.resolve(values.captures), directory, { recursive: true });
  }
  const manifestFile = path.join(directory, 'manifest.json');
  const good = readFileSync(manifestFile, 'utf8');
  const manifest = JSON.parse(good) as Manifest;
  const image = path.join(directory, manifest.captures.find(({ id }) => id === consoleTour.screens[0]!.id)!.files['1x'].file);
  const bytes = readFileSync(image);

  // An edited image, then a capture of another brand: neither may build.
  writeFileSync(image, stripes(1440, 900, 90));
  const edited = build(copy);
  if (edited.status === 0 || !edited.output.includes('is not the captured image')) problems.push('screenshots-test: the build accepted an edited image');
  writeFileSync(image, bytes);
  writeFileSync(manifestFile, JSON.stringify({ ...manifest, brandHash: '0'.repeat(64) }));
  const rebranded = build(copy);
  if (rebranded.status === 0 || !rebranded.output.includes('the brand registry changed')) problems.push('screenshots-test: the build accepted captures of another brand');
  writeFileSync(manifestFile, good);

  const switched = build(copy);
  if (switched.status !== 0) problems.push(`screenshots-test: the build with the screenshots failed\n${switched.output.slice(-3000)}`);
  else {
    // Every gate of the site on the switched-on build; a real capture of an unreleased dashboard is let through here only.
    const gates = (JSON.parse(readFileSync(path.join(copy, 'package.json'), 'utf8')) as { scripts: { gates: string } }).scripts.gates
      .replace('check-screenshots.ts', `check-screenshots.ts${values.captures === undefined ? '' : ' --allow-unreleased'}`);
    const { status } = spawnSync('sh', ['-c', gates], { cwd: copy, stdio: 'inherit' });
    if (status !== 0) problems.push('screenshots-test: a gate failed on the build with the screenshots');
  }
  process.exitCode = report('screenshots-test', problems);
}
