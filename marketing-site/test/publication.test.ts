// scripts/check-publication.ts: no address, internal host or key in any built file.
import assert from 'node:assert/strict';
import { test } from 'node:test';
import { brandHostProblems, publicationProblems } from '../scripts/check-publication.ts';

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

test('givenProviderOrRegionNameInAnyBuiltFile_whenScanned_thenReported', () => {
  assert.equal(publicationProblems({ '/_headers': '# deployed to Azure centralindia' }, '').length, 2);
});

test('givenHostUnderTheBrandDomain_whenNotAPublicHost_thenReported', () => {
  const files = { '/a.js': 'const api = "https://grafana.example.dev/"; const docs = "https://docs.example.dev/";' };
  assert.deepEqual(brandHostProblems(files, 'example.dev', ['docs.example.dev']), ['/a.js: host "grafana.example.dev" under the brand domain is not one of the public hosts']);
});
