import assert from 'node:assert/strict';
import { createHash } from 'node:crypto';
import { readdirSync, readFileSync } from 'node:fs';
import { test } from 'node:test';

// The self-hosted Inter font ships unmodified (docs/design/dashboard.md Q-D2 and section H.3): a
// changed binary or licence text fails here, because CI hashes the committed files against the
// checksums recorded with the release tag in src/styles/fonts/SHA256SUMS.

const FONTS = new URL('../src/styles/fonts/', import.meta.url);

function recordedChecksums(): Map<string, string> {
  const lines = readFileSync(new URL('SHA256SUMS', FONTS), 'utf8')
    .split('\n')
    .filter((line) => line.trim() !== '' && !line.startsWith('#'));
  return new Map(
    lines.map((line) => {
      const match = /^([0-9a-f]{64}) {2}([A-Za-z0-9._-]+)$/.exec(line);
      assert.ok(match, `malformed line in SHA256SUMS: ${line}`);
      return [match[2] ?? '', match[1] ?? ''];
    }),
  );
}

// ==================== FONT CHECKSUM TESTS ====================

test('givenCommittedFont_whenHashed_thenMatchesRecordedChecksum', () => {
  // Given
  const recorded = recordedChecksums();

  // When
  const actual = new Map(
    [...recorded.keys()].map((name) => [name, createHash('sha256').update(readFileSync(new URL(name, FONTS))).digest('hex')]),
  );

  // Then
  assert.deepEqual([...recorded.keys()].sort(), ['InterVariable.woff2', 'OFL.txt']);
  assert.deepEqual(actual, recorded);
});

test('givenFontsDirectory_whenListed_thenExactlyTheRecordedFilesAndSha256Sums', () => {
  // Given: a file added next to the font (another weight, a subset) would ship without a checksum
  const recorded = [...recordedChecksums().keys()];

  // When
  const listed = readdirSync(FONTS).sort();

  // Then
  assert.deepEqual(listed, [...recorded, 'SHA256SUMS'].sort());
});

test('givenCommittedLicence_whenRead_thenSilOpenFontLicence11WithoutReservedFontName', () => {
  // Given / When
  const licence = readFileSync(new URL('OFL.txt', FONTS), 'utf8');

  // Then
  assert.match(licence, /SIL Open Font License, Version 1\.1/);
  assert.match(licence, /^Copyright \(c\) 2016 The Inter Project Authors \(https:\/\/github\.com\/rsms\/inter\)\n/);
  assert.doesNotMatch(licence.split('\n')[0] ?? '', /Reserved Font Name/);
});
