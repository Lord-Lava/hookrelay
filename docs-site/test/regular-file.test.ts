// Unit tests of scripts/lib/regular-file.ts, which the local server, the Lighthouse runner and the
// site's checks use to read a file without checking its path before using it.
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

  test('givenMissingPathOrDirectory_whenRead_thenNull', () => {
    const directory = mkdtempSync(path.join(tmpdir(), 'regular-'));
    try {
      // Given
      mkdirSync(path.join(directory, 'docs'));

      // When / Then
      assert.equal(readRegularFile(path.join(directory, 'docs')), null);
      assert.equal(readRegularFile(path.join(directory, 'missing.html')), null);
    } finally {
      rmSync(directory, { recursive: true, force: true });
    }
  });

  test('givenFifo_whenRead_thenNullWithoutBlocking', (context) => {
    const directory = mkdtempSync(path.join(tmpdir(), 'regular-'));
    try {
      // Given: a FIFO, which an open without O_NONBLOCK would wait on until a writer came
      const fifo = path.join(directory, 'pipe');
      if (spawnSync('mkfifo', [fifo]).status !== 0) {
        context.skip('mkfifo is not available here');
        return;
      }

      // When / Then
      assert.equal(readRegularFile(fifo), null);
    } finally {
      rmSync(directory, { recursive: true, force: true });
    }
  });
});
