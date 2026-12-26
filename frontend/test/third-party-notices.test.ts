import assert from 'node:assert/strict';
import { spawnSync } from 'node:child_process';
import { mkdirSync, mkdtempSync, readFileSync, rmSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import { after, describe, test } from 'node:test';

import { noticesResponse } from '#server/notices.ts';

// The third-party notices of the image (F.4 review, U1): scripts/third-party-notices.mjs run as the
// Dockerfile runs it, against fixture lock files and installed packages, and the route that serves
// the file it writes.

const generator = fileURLToPath(new URL('../scripts/third-party-notices.mjs', import.meta.url));
const workDirectory = mkdtempSync(path.join(tmpdir(), 'third-party-notices-'));
after(() => rmSync(workDirectory, { recursive: true, force: true }));

const ISC = 'ISC License\n\nCopyright (c) 2026 Lucide Icons and Contributors\n';
const FEATHER = 'The following Lucide icons are derived from the Feather project:\n\ncheck, x\n\nThe MIT License (MIT) (for the icons listed above)\n\nCopyright (c) 2013-present Cole Bemis\n';
const REACT_MIT = 'MIT License\n\nCopyright (c) Meta Platforms, Inc. and affiliates.\n';
const ATKINSON_OFL = 'Copyright 2020-2024 The Atkinson Hyperlegible Next Project Authors (https://github.com/googlefonts/atkinson-hyperlegible-next)\n\nSIL OPEN FONT LICENSE Version 1.1\n';
const JETBRAINS_OFL = 'Copyright 2020 The JetBrains Mono Project Authors (https://github.com/JetBrains/JetBrainsMono)\n\nSIL OPEN FONT LICENSE Version 1.1\n';

interface Installed {
  readonly version?: string;
  readonly files?: Readonly<Record<string, string>>;
}

interface Fixture {
  readonly packages: Readonly<Record<string, Readonly<Record<string, unknown>>>>;
  readonly installed: Readonly<Record<string, Installed>>;
  readonly font?: boolean;
}

let fixtures = 0;

function project({ packages, installed, font = true }: Fixture): string {
  fixtures += 1;
  const root = path.join(workDirectory, `fixture-${fixtures}`);
  mkdirSync(root, { recursive: true });
  writeFileSync(path.join(root, 'package-lock.json'), JSON.stringify({ lockfileVersion: 3, packages: { '': { name: 'hookrelay-dashboard' }, ...packages } }));
  for (const [lockPath, { version, files = {} }] of Object.entries(installed)) {
    const directory = path.join(root, lockPath);
    mkdirSync(directory, { recursive: true });
    writeFileSync(path.join(directory, 'package.json'), JSON.stringify({ version: version ?? packages[lockPath]?.['version'] }));
    for (const [name, content] of Object.entries(files)) {
      writeFileSync(path.join(directory, name), content);
    }
  }
  mkdirSync(path.join(root, 'src/styles/fonts'), { recursive: true });
  if (font) {
    writeFileSync(path.join(root, 'src/styles/fonts/AtkinsonHyperlegibleNext-OFL.txt'), ATKINSON_OFL);
  }
  writeFileSync(path.join(root, 'src/styles/fonts/JetBrainsMono-OFL.txt'), JETBRAINS_OFL);
  return root;
}

function run(root: string, ...args: string[]): { status: number | null; stdout: string; stderr: string } {
  const result = spawnSync(process.execPath, [generator, '--root', root, ...args], { encoding: 'utf8' });
  return { status: result.status, stdout: result.stdout, stderr: result.stderr };
}

const LUCIDE = { 'node_modules/lucide-react': { version: '1.89.0', license: 'ISC' } };
const REACT = { 'node_modules/react': { version: '19.3.1', license: 'MIT' } };

// ==================== NOTICES FILE TESTS ====================

describe('scripts/third-party-notices.mjs', () => {
  test('givenRuntimePackagesAndFont_whenGenerated_thenEveryLicenceTextInFullAndDevelopmentPackagesLeftOut', () => {
    // Given
    const root = project({
      packages: { ...LUCIDE, ...REACT, 'node_modules/typescript': { version: '5.9.3', license: 'Apache-2.0', dev: true }, 'node_modules/csstype': { version: '3.2.3', license: 'MIT', devOptional: true } },
      installed: {
        'node_modules/lucide-react': { files: { LICENSE: `${ISC}\n---\n\n${FEATHER}` } },
        'node_modules/react': { files: { LICENSE: REACT_MIT } },
        'node_modules/typescript': { files: { 'LICENSE.txt': 'Apache' } },
      },
    });
    const out = path.join(root, 'THIRD-PARTY-NOTICES.txt');

    // When
    const result = run(root, '--out', out);

    // Then
    assert.equal(result.status, 0, result.stderr);
    const notices = readFileSync(out, 'utf8');
    assert.match(notices, /^lucide-react 1\.89\.0\nLicense: ISC\n\n--- node_modules\/lucide-react\/LICENSE ---\n\nISC License/m);
    assert.ok(notices.includes(FEATHER.trimEnd()), 'the MIT licence of the Feather-derived icons is carried in full');
    assert.match(notices, /^react 19\.3\.1\nLicense: MIT\n/m);
    assert.match(notices, /^Atkinson Hyperlegible Next 2\.001 \(font, atkinson-hyperlegible-next-latin-wght\.woff2\)\nLicense: OFL-1\.1\n\nCopyright 2020-2024 The Atkinson Hyperlegible Next Project Authors/m);
    assert.match(notices, /^JetBrains Mono 2\.304 \(font, jetbrains-mono-latin-wght\.woff2\)\nLicense: OFL-1\.1\n\nCopyright 2020 The JetBrains Mono Project Authors/m);
    assert.doesNotMatch(notices, /Inter/);
    assert.doesNotMatch(notices, /typescript|csstype/);
  });

  test('givenPackagesWithoutLicenceFile_whenGenerated_thenReviewedSourceUsedOrBuildFails', () => {
    // Given: server-only ships no licence file (its reviewed source is react's); another package neither
    const reviewed = project({
      packages: { ...REACT, 'node_modules/server-only': { version: '0.0.1', license: 'MIT' } },
      installed: { 'node_modules/react': { files: { LICENSE: REACT_MIT } }, 'node_modules/server-only': {} },
    });
    const unreviewed = project({
      packages: { 'node_modules/left-pad': { version: '1.3.0', license: 'WTFPL' } },
      installed: { 'node_modules/left-pad': {} },
    });

    // When
    const accepted = run(reviewed, '--out', path.join(reviewed, 'THIRD-PARTY-NOTICES.txt'));
    const refused = run(unreviewed, '--out', path.join(unreviewed, 'THIRD-PARTY-NOTICES.txt'));

    // Then
    assert.equal(accepted.status, 0, accepted.stderr);
    assert.match(readFileSync(path.join(reviewed, 'THIRD-PARTY-NOTICES.txt'), 'utf8'), /^server-only 0\.0\.1\nLicense: MIT\nLicence text: published by the React team[^\n]*\n\n--- node_modules\/react\/LICENSE ---/m);
    assert.equal(refused.status, 1);
    assert.match(refused.stderr, /node_modules\/left-pad has no licence file/);
    assert.throws(() => readFileSync(path.join(unreviewed, 'THIRD-PARTY-NOTICES.txt')), /ENOENT/);
  });

  const failures: ReadonlyArray<readonly [name: string, fixture: Fixture, message: RegExp]> = [
    ['givenRequiredPackageNotInstalled_whenGenerated_thenBuildFails', { packages: REACT, installed: {} }, /node_modules\/react is not installed/],
    [
      'givenInstalledVersionOtherThanLock_whenGenerated_thenBuildFails',
      { packages: REACT, installed: { 'node_modules/react': { version: '19.2.0', files: { LICENSE: REACT_MIT } } } },
      /node_modules\/react is installed at 19\.2\.0, the lock file has 19\.3\.1/,
    ],
    ['givenFontLicenceMissing_whenGenerated_thenBuildFails', { packages: {}, installed: {}, font: false }, /src\/styles\/fonts\/AtkinsonHyperlegibleNext-OFL\.txt is missing/],
  ];
  for (const [name, fixture, message] of failures) {
    test(name, () => {
      // Given
      const root = project(fixture);

      // When
      const result = run(root, '--out', path.join(root, 'THIRD-PARTY-NOTICES.txt'));

      // Then
      assert.equal(result.status, 1);
      assert.match(result.stderr, message);
    });
  }

  test('givenOptionalAndExcludedEntries_whenManifestPrinted_thenEveryRuntimeEntryClassifiedOnce', () => {
    // Given: a platform binary not installed here, and sharp, which next.config.ts keeps out of the image
    const root = project({
      packages: {
        ...REACT,
        'node_modules/@next/swc-win32-x64-msvc': { version: '16.5.0', license: 'MIT', optional: true },
        'node_modules/sharp': { version: '0.35.6', license: 'Apache-2.0', optional: true },
        'node_modules/sharp/node_modules/semver': { version: '7.8.6', license: 'ISC', optional: true },
        'node_modules/@img/sharp-libvips-linuxmusl-x64': { version: '1.3.5', license: 'LGPL-3.0-or-later', optional: true },
      },
      installed: { 'node_modules/react': { files: { LICENSE: REACT_MIT } }, 'node_modules/@img/sharp-libvips-linuxmusl-x64': {} },
    });

    // When
    const result = run(root, '--manifest', '--out', path.join(root, 'THIRD-PARTY-NOTICES.txt'));

    // Then
    assert.equal(result.status, 0, result.stderr);
    const manifest = JSON.parse(result.stdout) as Record<string, Array<{ path: string }>>;
    assert.deepEqual(manifest['included']?.map((item) => item.path), ['node_modules/react']);
    assert.deepEqual(manifest['notInstalled']?.map((item) => item.path), ['node_modules/@next/swc-win32-x64-msvc']);
    assert.deepEqual(manifest['notShipped']?.map((item) => item.path), [
      'node_modules/@img/sharp-libvips-linuxmusl-x64',
      'node_modules/sharp',
      'node_modules/sharp/node_modules/semver',
    ]);
    const notices = readFileSync(path.join(root, 'THIRD-PARTY-NOTICES.txt'), 'utf8');
    assert.match(notices, /^@img\/sharp-libvips-linuxmusl-x64 1\.3\.5 \(LGPL-3\.0-or-later\): not shipped: next\.config\.ts excludes it from \.next\/standalone$/m);
    assert.match(notices, /^@next\/swc-win32-x64-msvc 16\.5\.0 \(MIT\): optional, not installed on this platform$/m);
  });
});

// ==================== ROUTE TESTS ====================

describe('GET /third-party-notices', () => {
  test('givenNoticesFileInServerDirectory_whenRequested_thenPlainTextNotices', async () => {
    // Given
    const directory = mkdtempSync(path.join(workDirectory, 'server-'));
    writeFileSync(path.join(directory, 'THIRD-PARTY-NOTICES.txt'), 'HookRelay dashboard: third-party notices\n');

    // When
    const response = await noticesResponse(directory);

    // Then
    assert.equal(response.status, 200);
    assert.equal(response.headers.get('content-type'), 'text/plain; charset=utf-8');
    assert.equal(await response.text(), 'HookRelay dashboard: third-party notices\n');
  });

  test('givenNoNoticesFile_whenRequested_then404', async () => {
    // Given / When
    const response = await noticesResponse(mkdtempSync(path.join(workDirectory, 'empty-')));

    // Then
    assert.equal(response.status, 404);
  });
});
