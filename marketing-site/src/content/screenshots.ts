// The dashboard screenshots: their manifest (screenshots/manifest.json, written by the capture command,
// never by hand), the checks that keep a page from showing anything else, and the words the captures
// generate. A build with the switch on stops at the first problem; scripts/check-screenshots.ts checks
// the built site.
import { createHash } from 'node:crypto';
import { existsSync, readdirSync, readFileSync } from 'node:fs';
import path from 'node:path';
import { brand } from '../config/site.ts';
import { screenshots } from '../config/screenshots.ts';

export const THEMES = ['dark', 'light'] as const;
export const VIEWPORTS = ['desktop', 'mobile'] as const;
export const DENSITIES = ['1x', '2x'] as const;
export type Theme = (typeof THEMES)[number];
export type Viewport = (typeof VIEWPORTS)[number];
export type Density = (typeof DENSITIES)[number];

export interface ImageFile {
  file: string;
  width: number;
  height: number;
  bytes: number;
  sha256: string;
}

export interface Capture {
  id: string;
  route: string;
  title: string;
  theme: Theme;
  viewport: Viewport;
  /** CSS pixels of the viewport; the anchors use them too. */
  width: number;
  height: number;
  anchors: Record<string, { x: number; y: number; width: number; height: number }>;
  outline: string;
  files: Record<Density, ImageFile>;
}

export interface Manifest {
  seedVersion: number;
  capturedOn: string;
  browser: string;
  dashboardCommit: string;
  /** The release whose dashboard the images show; null for any other build, which is never published. */
  release: string | null;
  brandHash: string;
  acceleratedRetries: boolean;
  captures: Capture[];
}

/** A screen a page shows: its capture and the elements its callouts point at. */
export interface Placement {
  id: string;
  callouts: readonly { anchor: string }[];
}

export const MAX_IMAGE_BYTES = 200 * 1024;
export const MAX_CALLOUTS = 3;
const DIRECTORY = path.resolve(process.cwd(), 'screenshots');
const MANIFEST = 'manifest.json';
const IMAGE = /\.(?:png|jpe?g|webp|avif|gif)$/i;

/**
 * What of the brand registry the dashboard shows: its generated name module and its design tokens
 * (brand_hash of scripts/verify-docs-quickstart.py hashes the same files). A rebrand changes them, and
 * then no capture is current; a registry change that the dashboard does not show leaves them alone.
 */
const BRAND_OUTPUTS = ['frontend/src/lib/brand.ts', 'frontend/src/styles/tokens.generated.css'];

export function brandHash(repository = path.resolve(process.cwd(), '..')): string {
  const hash = createHash('sha256');
  for (const file of BRAND_OUTPUTS) hash.update(readFileSync(path.join(repository, file)));
  return hash.digest('hex');
}

export function loadManifest(directory = DIRECTORY): Manifest {
  const file = path.join(directory, MANIFEST);
  if (!existsSync(file)) throw new Error('screenshots are switched on without screenshots/manifest.json: run the capture command (README, "Dashboard screenshots")');
  return JSON.parse(readFileSync(file, 'utf8')) as Manifest;
}

export function findCapture(manifest: Manifest, id: string, theme: Theme, viewport: Viewport): Capture | undefined {
  return manifest.captures.find((capture) => capture.id === id && capture.theme === theme && capture.viewport === viewport);
}

/** Every reason the captures in `directory` must not be shown: a missing or stale manifest, an image
 * that is not the captured one, an image nobody captured, a callout that points at nothing. */
export function screenshotProblems(manifest: Manifest, placements: readonly Placement[], currentBrand: string, directory = DIRECTORY): string[] {
  const problems: string[] = [];
  if (manifest.brandHash !== currentBrand) {
    problems.push('the brand registry changed after the capture: capture again, or switch the screenshots off (src/config/screenshots.ts)');
  }
  if (!/^\d{4}-\d{2}-\d{2}$/.test(manifest.capturedOn)) problems.push('the manifest has no capture date');
  for (const { id, callouts } of placements) {
    if (callouts.length > MAX_CALLOUTS) problems.push(`${id}: more than ${MAX_CALLOUTS} callouts`);
    for (const theme of THEMES) {
      for (const viewport of VIEWPORTS) {
        const capture = findCapture(manifest, id, theme, viewport);
        if (capture === undefined) {
          problems.push(`${id}: no ${theme} ${viewport} capture in the manifest`);
          continue;
        }
        // The page's own title, read from the photographed dashboard: it names the product as the pixels do.
        if (!capture.title.endsWith(brand.productName)) problems.push(`${id}: the ${theme} ${viewport} capture shows another product name ("${capture.title}")`);
        // A phone shows less of the page: a callout may point below its first screen, and is then not listed there.
        for (const { anchor } of viewport === 'desktop' ? callouts : []) {
          if (capture.anchors[anchor] === undefined) problems.push(`${id}: the ${theme} capture measured no anchor "${anchor}"`);
        }
        for (const { file, sha256 } of DENSITIES.map((density) => capture.files[density])) {
          const location = path.join(directory, file);
          if (!existsSync(location)) problems.push(`${file} is missing`);
          else {
            const bytes = readFileSync(location);
            if (createHash('sha256').update(bytes).digest('hex') !== sha256) problems.push(`${file} is not the captured image (its SHA-256 differs from the manifest's)`);
            if (bytes.length > MAX_IMAGE_BYTES) problems.push(`${file} has ${bytes.length} bytes, more than ${MAX_IMAGE_BYTES}`);
          }
        }
      }
    }
  }
  const known = new Set(manifest.captures.flatMap((capture) => DENSITIES.map((density) => capture.files[density].file)));
  for (const file of imagesIn(directory).filter((name) => !known.has(name))) problems.push(`${file} is not in the manifest`);
  return problems;
}

export function imagesIn(directory = DIRECTORY): string[] {
  return existsSync(directory) ? readdirSync(directory).filter((name) => IMAGE.test(name)).sort() : [];
}

/** The images of the placed screens, each with its published path, which carries its hash. */
export function publishedImages(manifest: Manifest, placements: readonly Placement[]): { file: string; path: string; sha256: string }[] {
  return manifest.captures.filter((capture) => placements.some(({ id }) => id === capture.id))
    .flatMap((capture) => DENSITIES.map((density) => capture.files[density]))
    .map(({ file, sha256 }) => ({ file, sha256, path: imagePath({ file, sha256 }) }));
}

export function imagePath({ file, sha256 }: Pick<ImageFile, 'file' | 'sha256'>): string {
  return `/screenshots/${file.replace(/\.png$/, '')}.${sha256.slice(0, 8)}.png`;
}

export function imageBytes(file: string): Buffer {
  return readFileSync(path.join(DIRECTORY, file));
}

/** The caption of every image of a capture run: what the data is, and which dashboard it shows, when. */
export function captionOf(manifest: Pick<Manifest, 'capturedOn' | 'dashboardCommit' | 'release' | 'acceleratedRetries'>): string {
  const date = new Intl.DateTimeFormat('en-GB', { day: 'numeric', month: 'long', year: 'numeric', timeZone: 'UTC' }).format(new Date(`${manifest.capturedOn}T00:00:00Z`));
  const version = manifest.release ?? `unreleased build ${manifest.dashboardCommit.slice(0, 7)}`;
  return `Synthetic data. Captured from ${brand.productName} ${version} on ${date}.${manifest.acceleratedRetries ? ' Retry timing accelerated for the capture.' : ''}`;
}

/** The words the captures bring to the page, for the copy registry: nothing while they are off. */
export function capturedWords(): string[] {
  if (!screenshots.enabled) return [];
  const manifest = loadManifest();
  return [captionOf(manifest), ...manifest.captures.map((capture) => capture.title)];
}
