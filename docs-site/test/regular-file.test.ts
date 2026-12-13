// Unit tests of scripts/lib/regular-file.ts, which the local server and the Lighthouse runner use
// to read a file without checking its path before using it.
import assert from 'node:assert/strict';
import { spawnSync } from 'node:child_process';
import { mkdirSync, mkdtempSync, rmSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import path from 'node:path';
import { describe, test } from 'node:test';
import { readRegularFile } from '../scripts/lib/regular-file.ts';

describe('regular file reads', () => {
  test('givenRegularFile_whenRead_thenItsContents', () => {
    const directory = mkdtempSync(path.join(tmpdir(), 'regular-'));
    try {
      // Given
      writeFileSync(path.join(directory, 'index.html'), '<p>page</p>');

      // When / Then
      assert.equal(readRegularFile(path.join(directory, 'index.html'))?.toString('utf8'), '<p>page</p>');
    } finally {
      rmSync(directory, { recursive: true, force: true });
    }
  });

  test('givenMissingPathDirectoryOrFifo_whenRead_thenNullWithoutBlocking', () => {
    const directory = mkdtempSync(path.join(tmpdir(), 'regular-'));
    try {
      // Given: a directory, a missing path and a FIFO, which a plain open would wait on forever
      mkdirSync(path.join(directory, 'docs'));
      const fifo = path.join(directory, 'pipe');
      const made = spawnSync('mkfifo', [fifo]).status === 0;

      // When / Then
      assert.equal(readRegularFile(path.join(directory, 'docs')), null);
      assert.equal(readRegularFile(path.join(directory, 'missing.html')), null);
      if (made) assert.equal(readRegularFile(fifo), null);
    } finally {
      rmSync(directory, { recursive: true, force: true });
    }
  });
});
