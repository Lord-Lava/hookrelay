// Third-party notices of the dashboard image (F.4 review, finding U1; AGENTS.md section 4.1).
//
// Usage (from frontend/): node scripts/third-party-notices.mjs [--out FILE] [--manifest] [--root DIR]
//
// Reads package-lock.json and the installed packages under DIR (default: the current directory)
// and writes THIRD-PARTY-NOTICES.txt: for every runtime lock entry (neither dev nor devOptional)
// its name, version, licence and the full text of each licence file the package ships (LICENSE,
// LICENCE, COPYING or NOTICE, in any letter case and with any extension; lucide-react's includes
// the MIT licence of its Feather-derived icons), then both typefaces with their OFL texts, then the
// runtime lock entries that carry no text here and why: not shipped (next.config.ts keeps them out
// of .next/standalone) or optional and not installed on this platform. --manifest prints the same
// classification as JSON on standard output, which scripts/check-frontend.py (rule 11) compares
// with the lock file. The Dockerfile's build stage runs it, and the image serves the file at
// /third-party-notices.
//
// Exit status 1, and no file written, when a runtime entry that ships is not installed, its
// installed version differs from the lock file, it has no licence file and no reviewed source in
// LICENCE_TEXT_FROM, or a font licence is missing. Standard library only.
import { existsSync, readdirSync, readFileSync, writeFileSync } from 'node:fs';
import path from 'node:path';
import { parseArgs } from 'node:util';

const LICENCE_FILE = /^(?:licen[cs]e|copying|notice)(?:[.-][^/]*)?$/i;
// The packages next.config.ts excludes from .next/standalone (outputFileTracingExcludes), so the
// image never ships them; the image build fails if sharp or @img is traced again (F.3 H.1).
const NOT_SHIPPED = /^node_modules\/(?:sharp|@img\/[^/]+|@next\/safe-image-optimization(?:-[^/]+)?)(?:\/|$)/;
// Packages published without a licence file: the reviewed source of their licence text, recorded in
// docs/dependency-review.md ("Third-party notices").
const LICENCE_TEXT_FROM = {
  'client-only': {
    package: 'node_modules/react',
    reason: 'published by the React team from facebook/react (its bugs URL) without a licence file; the MIT licence of that repository, as react ships it',
  },
  'server-only': {
    package: 'node_modules/react',
    reason: 'published by the React team from facebook/react (its bugs URL) without a licence file; the MIT licence of that repository, as react ships it',
  },
};
// The brand registry's typefaces (brand/assets/fonts/, copied by scripts/build-brand.py).
const FONTS = [
  {
    name: 'Atkinson Hyperlegible Next',
    version: '2.001',
    asset: 'src/styles/fonts/atkinson-hyperlegible-next-latin-wght.woff2',
    license: 'OFL-1.1',
    licenceFile: 'src/styles/fonts/AtkinsonHyperlegibleNext-OFL.txt',
  },
  {
    name: 'JetBrains Mono',
    version: '2.304',
    asset: 'src/styles/fonts/jetbrains-mono-latin-wght.woff2',
    license: 'OFL-1.1',
    licenceFile: 'src/styles/fonts/JetBrainsMono-OFL.txt',
  },
];
const RULE = '-'.repeat(78);

function packageName(lockPath, entry) {
  return entry.name ?? lockPath.slice(lockPath.lastIndexOf('node_modules/') + 'node_modules/'.length);
}

function licenceFiles(directory) {
  return readdirSync(directory, { withFileTypes: true })
    .filter((file) => file.isFile() && LICENCE_FILE.test(file.name))
    .map((file) => file.name)
    .sort();
}

/** The classification of every runtime lock entry, and the problems that stop the build. */
function classify(root) {
  const lock = JSON.parse(readFileSync(path.join(root, 'package-lock.json'), 'utf8'));
  const manifest = { included: [], notShipped: [], notInstalled: [], fonts: [], problems: [] };
  const entries = Object.entries(lock.packages ?? {})
    .filter(([lockPath, entry]) => lockPath !== '' && !entry.dev && !entry.devOptional)
    .sort(([first], [second]) => first.localeCompare(second));
  for (const [lockPath, entry] of entries) {
    const item = { path: lockPath, name: packageName(lockPath, entry), version: entry.version ?? '', license: entry.license ?? '' };
    const directory = path.join(root, lockPath);
    if (NOT_SHIPPED.test(lockPath)) {
      manifest.notShipped.push({ ...item, reason: 'not shipped: next.config.ts excludes it from .next/standalone' });
      continue;
    }
    if (!existsSync(path.join(directory, 'package.json'))) {
      if (entry.optional === true) {
        manifest.notInstalled.push({ ...item, reason: 'optional, not installed on this platform' });
      } else {
        manifest.problems.push(`${lockPath} is not installed`);
      }
      continue;
    }
    const installed = JSON.parse(readFileSync(path.join(directory, 'package.json'), 'utf8'));
    if (installed.version !== entry.version) {
      manifest.problems.push(`${lockPath} is installed at ${installed.version}, the lock file has ${entry.version}`);
      continue;
    }
    let files = licenceFiles(directory).map((file) => path.posix.join(lockPath, file));
    let source;
    const fallback = LICENCE_TEXT_FROM[item.name];
    if (files.length === 0 && fallback !== undefined && existsSync(path.join(root, fallback.package))) {
      files = licenceFiles(path.join(root, fallback.package)).map((file) => path.posix.join(fallback.package, file));
      source = fallback.reason;
    }
    if (files.length === 0) {
      manifest.problems.push(`${lockPath} has no licence file`);
      continue;
    }
    manifest.included.push({ ...item, licenceFiles: files, ...(source === undefined ? {} : { source }) });
  }
  for (const font of FONTS) {
    if (existsSync(path.join(root, font.licenceFile))) {
      manifest.fonts.push(font);
    } else {
      manifest.problems.push(`${font.licenceFile} is missing`);
    }
  }
  return manifest;
}

function text(root, relative) {
  return readFileSync(path.join(root, relative), 'utf8').replace(/\r\n/g, '\n').trimEnd();
}

/** THIRD-PARTY-NOTICES.txt for a manifest without problems; productName from the brand module. */
function render(root, manifest, productName) {
  const lines = [
    `${productName} dashboard: third-party notices`,
    '',
    `The ${productName} dashboard uses the open-source software and the fonts below. Each entry gives the`,
    'licence and the full licence text that the component is distributed with. Generated from',
    'package-lock.json and the installed packages when the image was built',
    '(frontend/scripts/third-party-notices.mjs).',
  ];
  for (const item of manifest.included) {
    lines.push('', RULE, `${item.name} ${item.version}`, `License: ${item.license}`);
    if (item.source !== undefined) {
      lines.push(`Licence text: ${item.source}`);
    }
    for (const file of item.licenceFiles) {
      lines.push('', `--- ${file} ---`, '', text(root, file));
    }
  }
  for (const font of manifest.fonts) {
    lines.push('', RULE, `${font.name} ${font.version} (font, ${path.posix.basename(font.asset)})`, `License: ${font.license}`, '', text(root, font.licenceFile));
  }
  const other = [...manifest.notShipped, ...manifest.notInstalled].sort((first, second) => first.path.localeCompare(second.path));
  if (other.length > 0) {
    lines.push('', RULE, 'Runtime entries of package-lock.json that the image does not contain', '');
    for (const item of other) {
      lines.push(`${item.name} ${item.version} (${item.license}): ${item.reason}`);
    }
  }
  return `${lines.join('\n')}\n`;
}

async function main() {
  const { values } = parseArgs({
    options: { out: { type: 'string' }, manifest: { type: 'boolean', default: false }, root: { type: 'string', default: '.' } },
  });
  const root = path.resolve(values.root);
  const manifest = classify(root);
  if (values.manifest) {
    process.stdout.write(`${JSON.stringify(manifest)}\n`);
  }
  if (manifest.problems.length > 0) {
    for (const problem of manifest.problems) {
      process.stderr.write(`third-party-notices: ${problem}\n`);
    }
    process.exit(1);
  }
  if (values.out !== undefined) {
    // The generated brand module (src/lib/brand.ts, from brand/brand.json), loaded only to write the
    // notices: --manifest alone stays plain JavaScript for older Node.js versions (scripts/check-frontend.py).
    const { brand } = await import('../src/lib/brand.ts');
    writeFileSync(values.out, render(root, manifest, brand.productName));
    process.stderr.write(`third-party-notices: ${manifest.included.length} packages and ${manifest.fonts.length} fonts in ${values.out}\n`);
  }
}

await main();
