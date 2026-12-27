// The scan of the deploy workflow's outputs, artefacts and logs (MW.5 requirement 4): sentinel tokens,
// key rings, captured mail and credentials are found wherever they land, and reported by file and
// category only; the committed site's own files hold none.
import assert from 'node:assert/strict';
import { execFileSync } from 'node:child_process';
import { mkdtempSync, mkdirSync, symlinkSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import path from 'node:path';
import { describe, test } from 'node:test';
import { pack } from '../../docs-site/scripts/lib/tar.ts';
import { scanPaths, scanText } from '../scripts/scan-deploy-output.ts';
import { publishedVectors } from '../src/content/vectors.ts';

const UUID = '6f3c1d2e-8a4b-4c5d-9e6f-7a8b9c0d1e2f';
/** An address outside the reserved test domains, built at run time so no such address is committed. */
const outside = (local: string, domain: string) => [local, domain].join('@');
const SENTINELS: [string, string][] = [
  ['manage-or-one-click-token', `see https://p.example/manage/#token=m1.1.${UUID}.1.abcdefghijklmnopqrstuvwxyzAB`],
  ['manage-or-one-click-token', `u1.1.${UUID}.2.ABCDEFGHIJKLMNOPQRSTUVWXYZab`],
  ['unsubscribe-path-token', 'POST /api/v1/waitlist/unsubscribe/u1.1.zzzzzzzz 200'],
  ['link-fragment-token', 'https://p.example/confirm/#token=AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA'],
  ['token-field', '{"status":"confirmed","followUpToken":"f-sentinel-0123456789"}'],
  ['token-field', '{"challengeToken":"XXXX.DUMMY.TOKEN.XXXX"}'],
  ['captured-mail', '"List-Unsubscribe": "<https://p.example/api/v1/waitlist/unsubscribe/x>"'],
  ['captured-mail', '{"id":"x","body_ciphertext":[1,2,3]}'],
  ['key-ring-entry', '{"prev-1":"AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA"}'],
  ['bearer-credential', 'Authorization: Bearer abcdefghijklmnopqrstuvwx0123'],
  ['cloudflare-token-assignment', 'CLOUDFLARE_API_TOKEN=abcdefghijklmnopqrstuvwx0123'],
  ['private-key', '-----BEGIN PRIVATE KEY-----'],
  ['turnstile-secret', 'secret=0x4AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA'],
  // Built at run time, so that no text of a key's shape is committed.
  ['mail-provider-key', `RESEND_API_KEY: ${['re', 'AbCdEf12', 'x'.repeat(24)].join('_')}`],
  ['event-signing-secret', `PROVIDER_EVENTS_KEY=${['whsec', 'A'.repeat(32)].join('_')}`],
  // What Wrangler prints after an authentication error (an account named after the user's address).
  ['email-address', `| ${outside('person.name', 'mail-provider-sentinel.dev')}'s Account | *** |`],
  ['email-address', `You are logged in with an OAuth Token, associated with the email ${outside('someone', 'company-sentinel.co.uk')}.`],
];

describe('scan of deploy outputs (requirement 4)', () => {
  test('givenSentinelInALogOrReport_whenScanned_thenFoundByCategoryWithoutTheValue', () => {
    for (const [category, text] of SENTINELS) {
      const findings = scanText('job.log', `2026-12-16T00:00:00Z ${text}\n`);
      assert.ok(findings.some((finding) => finding.category === category), `${category}: ${JSON.stringify(findings)}`);
      assert.ok(findings.every((finding) => !JSON.stringify(finding).includes(text)));
    }
  });

  test('givenListedSentinelValue_whenAnywhereInTheOutputs_thenFound', () => {
    assert.deepEqual(scanText('summary.md', 'value=sentinel-value-42 end', ['sentinel-value-42']), [{ file: 'summary.md', category: 'sentinel' }]);
    assert.deepEqual(scanText('summary.md', 'nothing here', ['sentinel-value-42']), []);
  });

  test('givenSentinelInsideATarArtefactOrANestedDirectory_whenScanned_thenFound', () => {
    const work = mkdtempSync(path.join(tmpdir(), 'scan-'));
    writeFileSync(path.join(work, 'a.tar'), pack([{ path: 'site', type: 'directory' }, { path: 'site/x.js', type: 'file', data: Buffer.from(SENTINELS[0]![1]) }]));
    mkdirSync(path.join(work, 'logs', '3_check'), { recursive: true });
    writeFileSync(path.join(work, 'logs', '3_check', '5_step.txt'), SENTINELS[3]![1]);
    writeFileSync(path.join(work, 'logs', 'clean.txt'), 'check: PASS');
    const findings = scanPaths([work]);
    assert.deepEqual(findings.map((finding) => finding.category).sort(), ['link-fragment-token', 'link-fragment-token', 'manage-or-one-click-token']);
  });

  test('givenSymbolicLinkOrNamedPipe_whenScanned_thenReportedWithoutBeingRead', () => {
    // Given: a link to a file with a sentinel outside the scanned directory, and a pipe that nobody writes to
    const outsideWork = mkdtempSync(path.join(tmpdir(), 'scan-outside-'));
    writeFileSync(path.join(outsideWork, 'target.txt'), SENTINELS[0]![1]);
    const work = mkdtempSync(path.join(tmpdir(), 'scan-'));
    symlinkSync(path.join(outsideWork, 'target.txt'), path.join(work, 'link.txt'));
    execFileSync('mkfifo', [path.join(work, 'pipe.log')]);

    // When / Then
    assert.deepEqual(scanPaths([work]), [{ file: path.join(work, 'link.txt'), category: 'symbolic-link' }, { file: path.join(work, 'pipe.log'), category: 'not-a-regular-file' }]);
  });

  test('givenMissingPath_whenScanned_thenTheScanFails', () => {
    const work = mkdtempSync(path.join(tmpdir(), 'scan-'));
    assert.throws(() => scanPaths([path.join(work, 'missing', 'x.log')]), /ENOENT/);
  });

  test('givenOrdinaryDeployOutput_whenScanned_thenNoFinding', () => {
    for (const text of ['{"check":"/early-access/ headers","result":"PASS"}', 'Uploaded marketing-preview (3.1 sec)', '"List-Unsubscribe-Post": "List-Unsubscribe=One-Click"',
      'headers["List-Unsubscribe"] = `<${origin}/api/v1/waitlist/unsubscribe/${token}>`', 'data-sitekey="1x00000000000000000000AA"', 'Current Version ID: 5b4c3d2e-1f0a-4b9c-8d7e-6f5a4b3c2d1e',
      // Reserved test domains, GitHub's noreply addresses and package versions are no addresses to report.
      'deploy-check-0a1b2c3d4e5f@example.com accepted', 'tester@demo.test', 'x@sub.example.org', outside('0+sentinel', 'users.noreply.github.com'),
      'npm warn deprecated glob@7.2.3', 'node_modules/@esbuild/linux-arm64', 'wrangler@4.173.1']) {
      assert.deepEqual(scanText('ok.log', text), [], text);
    }
  });

  test('givenPublishedSigningTestVectors_whenScanned_thenAllowedOnlyAsExactValues', () => {
    const vectors = publishedVectors();
    for (const vector of [vectors.k1Secret, vectors.k1LegacySecret, vectors.k2Secret, vectors.k2LegacySecret]) {
      assert.deepEqual(scanText('playground/index.html', `<code>${vector}</code>`), []);
      assert.deepEqual(scanText('playground/index.html', `<code>${vector}extra</code>`), [{ file: 'playground/index.html', category: 'event-signing-secret' }]);
    }
    const unknown = ['whsec', 'B'.repeat(32)].join('_');
    assert.deepEqual(scanText('index.html', `${vectors.k1Secret} ${unknown}`), [{ file: 'index.html', category: 'event-signing-secret' }]);
  });
});
