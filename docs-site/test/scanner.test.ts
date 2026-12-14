// Unit tests of scripts/scan-dist.ts (Section 6.8). Red first: one fixture per pattern, and the
// published values that must pass.
import assert from 'node:assert/strict';
import { gzipSync } from 'node:zlib';
import { describe, test } from 'node:test';
import { wireContract } from '../src/brand.ts';
import { containerNames, kindOf, provenance, publishableCode, scanFiles, type ScanContext } from '../scripts/scan-dist.ts';

const K1 = 'whsec_AQIDBAUGBwgJCgsMDQ4PEBESExQVFhcYGRobHB0eHyA=';
const CONTEXT: ScanContext = {
  allowedSecrets: new Set([K1]),
  apiKeyPlaceholder: wireContract.apiKeyPlaceholder,
  publishedPaths: new Set(['docs/receiving-webhooks.md']),
  containerNames: ['backend', 'keycloak-edge'],
  allowedEmails: new Set(),
};

function scan(text: string, name = 'guides/index.html'): string[] {
  return scanFiles([{ name, bytes: Buffer.from(text) }], CONTEXT);
}

/** A PNG file of the given chunks (type, data); the scanner does not read the CRCs, left zero. */
function png(...chunks: [string, string][]): Buffer {
  const parts = [Buffer.from([0x89, 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a])];
  for (const [type, data] of chunks) {
    const length = Buffer.alloc(4);
    length.writeUInt32BE(Buffer.byteLength(data, 'latin1'));
    parts.push(length, Buffer.from(type, 'latin1'), Buffer.from(data, 'latin1'), Buffer.alloc(4));
  }
  return Buffer.concat(parts);
}

// Pixel data whose bytes happen to read as an address, a path, a host and a marker.
const PIXELS: [string, string][] = [['IHDR', 'x'.repeat(13)], ['IDAT', 'TODO 10.0.0.7 ops@example.org /Users/x localhost']];
const END: [string, string] = ['IEND', ''];

describe('publication scanner', () => {
  // ==================== PUBLISHED VALUES PASS ====================

  test('givenPublishedTestVector_whenScanned_thenPasses', () => {
    assert.deepEqual(scan(`<code>${K1}</code> and the prefix ${wireContract.signingSecretPrefix} alone`), []);
  });

  test('givenDocumentedPlaceholderAndRanges_whenScanned_thenPasses', () => {
    // Given: the API key placeholder, its format description, documentation-range addresses and a
    // published contract path
    const text = `${wireContract.apiKeyPlaceholder} hr_live_<12 letters or digits> 192.0.2.10 198.51.100.7 203.0.113.1 2001:db8::1 docs/receiving-webhooks.md 18:21:58 1.42.998.998`;

    // When / Then
    assert.deepEqual(scan(text), []);
  });

  // ==================== FORBIDDEN CONTENT FAILS ====================

  test('givenWorkstationPathInDist_whenScanned_thenFails', () => {
    for (const text of ['/Users/someone/project', '/home/runner/work', '/tmp/build', 'file:///etc/passwd', 'C:\\Users\\x']) {
      assert.ok(scan(text).some((problem) => problem.includes('workstation-path')), text);
    }
  });

  test('givenRealLookingApiKey_whenScanned_thenFails', () => {
    // Given: a key in the contract's format that is not the placeholder, and a loose hr_live_ token
    const key = ['hr', 'live', 'Q7mZx2Lk9pTb', 'V8tqf3J6m9aGkZx0q1Wl2bN4cYp7rS5uE_hDiK-oLwA'].join('_');

    // When / Then
    assert.ok(scan(key).some((problem) => problem.includes('api-key')));
    assert.ok(scan(['hr', 'live', 'abc'].join('_')).some((problem) => problem.includes('api-key-token')));
  });

  test('givenUnpublishedSigningSecret_whenScanned_thenFails', () => {
    assert.ok(scan('whsec_bm90LWEtcHVibGlzaGVkLXRlc3QtdmVjdG9y').some((problem) => problem.includes('signing-secret')));
  });

  test('givenSecretShapedStrings_whenScanned_thenEachFails', () => {
    const cases: [string, string][] = [
      // Built at run time, so the repository's own secret scanners never see a literal.
      ['pem-block', ['-----BEGIN', 'PRIVATE', 'KEY-----'].join(' ')],
      ['jwt', ['eyJhbGciOiJIUzI1NiJ9', 'eyJzdWIiOiIxMjM0NTY3ODkwIn0', 'dozjgNryP4J3jVmNHl0w5N'].join('.')],
      ['aws-access-key', ['AKIA', 'IOSFODNN7EXAMPLE'].join('')],
      ['github-token', `ghp_${'a'.repeat(36)}`],
    ];
    for (const [rule, text] of cases) {
      assert.ok(scan(text).some((problem) => problem.includes(rule)), rule);
    }
  });

  test('givenInternalHostsAndAddresses_whenScanned_thenFail', () => {
    const cases: [string, string][] = [
      ['internal-host', 'hr-beta.westeurope.cloudapp.azure.com'],
      ['internal-host', 'http://localhost:8080'],
      ['internal-host', 'db.internal'],
      ['internal-host', 'http://backend:8080/v1/events'],
      ['internal-host', '//keycloak-edge/realms'],
      ['ipv4-literal', '10.20.0.5'],
      ['ipv4-literal', '8.8.8.8'],
      ['ipv6-literal', 'fd00::1'],
      ['ipv6-literal', '::1'],
    ];
    for (const [rule, text] of cases) {
      assert.ok(scan(text).some((problem) => problem.includes(rule)), text);
    }
  });

  test('givenServiceNameAsAWord_whenScanned_thenPasses', () => {
    assert.deepEqual(scan('The backend accepts the event.'), []);
  });

  test('givenPersonalEmailAddress_whenScanned_thenFails', () => {
    assert.ok(scan('Write to someone@example.org').some((problem) => problem.includes('email-address')));
  });

  test('givenInternalReferences_whenScanned_thenFail', () => {
    for (const text of ['see ADR-039', 'decision D-DD18', 'step R9.1', 'docs/runbooks/outbox.md', 'AUTH_PLAN', 'backend/src/main']) {
      assert.ok(scan(text).length > 0, text);
    }
  });

  test('givenTemplateResidue_whenScanned_thenFails', () => {
    assert.ok(scan('Hello {{ name }}').some((problem) => problem.includes('template-residue')));
    assert.ok(scan('TODO: write this').some((problem) => problem.includes('todo-marker')));
  });

  test('givenCompressedPagefindFragmentHidingAnAddress_whenScanned_thenFails', () => {
    // Given: Pagefind stores page text gzip-compressed
    const fragment = gzipSync(Buffer.from('pagefind_dcd{"content":"call 10.0.0.7 on the host"}'));

    // When
    const problems = scanFiles([{ name: 'pagefind/fragment/en_1.pf_fragment', bytes: fragment }], CONTEXT);

    // Then
    assert.ok(problems.some((problem) => problem.includes('ipv4-literal: 10.0.0.7')), problems.join('\n'));
  });

  // ==================== FILE KINDS ====================

  test('givenThirdPartyAsset_whenScanned_thenOnlySecretPathAndHostRulesApply', () => {
    // Given: an author's address and template syntax inside a bundled library
    const text = 'author@example.org {{x}} ADR-001';

    // When / Then
    const origins = provenance([{ environment: 'client', fileName: '_astro/ui-core.js', importedCss: [],
      modules: ['/repo/docs-site/node_modules/@pagefind/default-ui/ui-core.js'] }]);
    assert.equal(kindOf('_astro/ui-core.js', origins), 'third-party');
    assert.deepEqual(scanFiles([{ name: '_astro/ui-core.js', bytes: Buffer.from(text) }], CONTEXT, origins), []);
    assert.ok(scanFiles([{ name: '_astro/ui-core.js', bytes: Buffer.from('/home/user/') }], CONTEXT, origins).length > 0);
    assert.equal(kindOf('pagefind/wasm.en.pagefind'), 'binary');
    assert.equal(kindOf('index.html'), 'content');
  });

  test('givenFirstPartyComponentScript_whenScanned_thenEveryContentRuleApplies', () => {
    // Given: a client chunk built from one of the site's own components, next to a third-party chunk
    const records = [
      { environment: 'client', fileName: '_astro/Claim.astro_astro_type_script.js', importedCss: [],
        modules: ['/repo/docs-site/src/components/Claim.astro?astro&type=script&index=0&lang.ts'] },
      { environment: 'client', fileName: '_astro/ui-core.js', importedCss: [],
        modules: ['/repo/docs-site/node_modules/@pagefind/default-ui/ui-core.js'] },
    ];
    const text = 'see docs/runbooks/outbox.md, call 10.0.0.7, mail ops@example.org (ADR-039)';
    const origins = provenance(records);

    // When
    const firstParty = scanFiles([{ name: '_astro/Claim.astro_astro_type_script.js', bytes: Buffer.from(text) }], CONTEXT, origins);
    const thirdParty = scanFiles([{ name: '_astro/ui-core.js', bytes: Buffer.from('ops@example.org ADR-039') }], CONTEXT, origins);

    // Then
    for (const rule of ['internal-document', 'ipv4-literal', 'email-address', 'adr-number']) {
      assert.ok(firstParty.some((problem) => problem.includes(rule)), `${rule}: ${firstParty.join(' | ')}`);
    }
    assert.deepEqual(thirdParty, []);
  });

  test('givenOlderVersionOfACombinedTree_whenClassified_thenItsBundlesGetSecretRulesAndItsPagesEveryRule', () => {
    // Given: a kept older version under /v0.3/ (step DD.4), whose bundles the latest build's module graph does not know
    const older = new Set(['v0.3']);
    const bundle = { name: 'v0.3/_astro/ui-core.B1.js', bytes: Buffer.from('jan@example.org {{x}}') };

    // Then: its bundles get the secret rules, its pages and everything else of it every rule
    assert.equal(kindOf('v0.3/_astro/ui-core.B1.js', new Map(), older), 'third-party');
    assert.equal(kindOf('v0.3/pagefind/pagefind-ui.js', new Map(), older), 'third-party');
    assert.equal(kindOf('v0.3/pagefind/wasm.en.pagefind', new Map(), older), 'binary');
    assert.equal(kindOf('v0.3/api/index.html', new Map(), older), 'content');
    assert.equal(kindOf('v0.3/release.json', new Map(), older), 'content');
    assert.deepEqual(scanFiles([bundle], CONTEXT, new Map(), older), []);
    assert.ok(scanFiles([{ ...bundle, bytes: Buffer.from('/home/user/') }], CONTEXT, new Map(), older).length > 0);
    assert.ok(scanFiles([{ name: 'v0.3/api/index.html', bytes: Buffer.from('ops@example.org') }], CONTEXT, new Map(), older).length > 0);
    // a directory that is not a listed older version is scanned as the latest build's own
    assert.equal(kindOf('v0.2/_astro/ui-core.B1.js', new Map(), older), 'content');
  });

  test('givenBundleTheModuleGraphDoesNotExplain_whenClassified_thenContent', () => {
    // Given: a script nothing attributes, and a stylesheet that carries the site's own styles
    const origins = provenance([{ environment: 'prerender', fileName: 'chunks/common.mjs', importedCss: ['_astro/common.css'],
      modules: ['/repo/docs-site/node_modules/@astrojs/starlight/style/props.css', '/repo/docs-site/src/styles/site.css'] }]);

    // Then
    assert.equal(kindOf('_astro/unknown.js', origins), 'content');
    assert.equal(kindOf('_astro/common.css', origins), 'content');
    assert.equal(kindOf('_astro/ec.0vx5m.js', origins), 'third-party');
  });

  // ==================== IMAGES ====================

  test('givenPngWithPixelChunksOnly_whenScanned_thenPixelDataNotReadAsText', () => {
    // Given
    const image = png(...PIXELS, END);

    // When / Then: built into _astro/ and kept in src/assets/, a PNG gets the image rules
    assert.equal(kindOf('_astro/api-keys.B7x2kQ.png'), 'image');
    assert.equal(kindOf('docs-site/src/assets/dashboard-tour/api-keys.png'), 'image');
    assert.deepEqual(scanFiles([{ name: '_astro/api-keys.B7x2kQ.png', bytes: image }], CONTEXT), []);
  });

  test('givenPngWithTextOrMetadata_whenScanned_thenFails', () => {
    // Given: each chunk that can carry text, an unknown chunk, and data after the end chunk
    const cases: [string, Buffer][] = [
      ['tEXt', png(...PIXELS, ['tEXt', 'Comment\0captured on a workstation'], END)],
      ['iTXt', png(...PIXELS, ['iTXt', 'Author\0\0\0\0\0someone'], END)],
      ['zTXt', png(...PIXELS, ['zTXt', 'Software\0\0x'], END)],
      ['eXIf', png(...PIXELS, ['eXIf', 'MM\0*'], END)],
      ['iCCP', png(['IHDR', 'x'.repeat(13)], ['iCCP', 'Display of a workstation\0\0x'], ['IDAT', 'x'], END)],
      ['tIME', png(...PIXELS, ['tIME', '\x07\xea\x0c\x0e\x0a\x00\x00'], END)],
      ['unknown', png(...PIXELS, ['prVt', 'anything'], END)],
      ['after IEND', Buffer.concat([png(...PIXELS, END), Buffer.from('trailing text')])],
    ];

    for (const [label, bytes] of cases) {
      // When
      const problems = scanFiles([{ name: '_astro/x.png', bytes }], CONTEXT);

      // Then
      assert.ok(problems.some((problem) => problem.includes(': image-metadata: ')), `${label}: ${problems.join(' | ')}`);
    }
  });

  test('givenNonPngOrTruncatedImage_whenScanned_thenFails', () => {
    // Given: another format under a .png name, a PNG without its end chunk, a PNG cut inside a chunk
    const cases = [Buffer.from('GIF89a'), png(...PIXELS), png(...PIXELS, END).subarray(0, 30)];

    for (const bytes of cases) {
      // When
      const problems = scanFiles([{ name: 'docs-site/src/assets/x.png', bytes }], CONTEXT);

      // Then
      assert.ok(problems.some((problem) => problem.includes(': image-format: ')), problems.join(' | '));
    }
  });

  test('givenSecretInImageBytes_whenScanned_thenFails', () => {
    // Given
    const image = png(...PIXELS, ['IDAT', ' whsec_bm90LWEtcHVibGlzaGVkLXRlc3QtdmVjdG9y'], END);

    // When / Then: the secret rules read an image's bytes too
    assert.ok(scanFiles([{ name: '_astro/x.png', bytes: image }], CONTEXT).some((problem) => problem.includes('signing-secret')));
  });

  test('givenSiteSourceCode_whenPrepared_thenCommentsAndImportsDroppedAndStringsKept', () => {
    // Given
    const code = "import x from '../../scripts/lib/sources.ts';\n// see docs/runbooks\n/* ADR-039 */\nconst host = 'http://10.0.0.9';\n";

    // When
    const kept = publishableCode(code);

    // Then
    assert.doesNotMatch(kept, /scripts\/lib|runbooks|ADR-039/);
    assert.ok(scanFiles([{ name: 'docs-site/src/x.ts', bytes: Buffer.from(kept), kind: 'content' }], CONTEXT)
      .some((problem) => problem.includes('ipv4-literal: 10.0.0.9')));
  });

  test('givenComposeFile_whenContainerNamesRead_thenServicesHostnamesAndAliases', () => {
    const compose = 'name: x\nservices:\n  backend:\n    image: a\n  rabbitmq:\n    hostname: broker\n    networks:\n      edge:\n        aliases: [keycloak-edge]\nnetworks:\n  edge: {}\n';
    assert.deepEqual(containerNames(compose), ['backend', 'broker', 'keycloak-edge', 'rabbitmq']);
  });
});
