// scripts/check-publication.ts: no address, internal host or key in any built file.
import assert from 'node:assert/strict';
import { test } from 'node:test';
import { publicationProblems } from '../scripts/check-publication.ts';

test('givenAddressesHostsOrKeysInBuiltFiles_whenScanned_thenEachIsReported', () => {
  const files = {
    '/a.html': '<p data-x="10.0.0.12">ops@example.org</p>',
    '/b.js': 'fetch("http://db.internal:5432")',
    '/c.txt': '-----BEGIN RSA PRIVATE KEY-----',
    '/d.css': '/* fe80::1:2:3 */',
  };
  assert.equal(publicationProblems(files, '').length, 5);
});

test('givenVersionsAndPublishedExamples_whenScanned_thenNothingIsReported', () => {
  const files = { '/a.html': '<p>Astro 7.5.1, Node.js 26.15.0, see receiver@example.com</p>' };
  assert.deepEqual(publicationProblems(files, 'Write to receiver@example.com for the example.'), []);
});
