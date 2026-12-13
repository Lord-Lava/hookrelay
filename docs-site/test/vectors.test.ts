// Unit tests of the contract readers: the vectors of docs/receiving-webhooks.md section 8 and its
// section 9 examples, read from the real contract.
import assert from 'node:assert/strict';
import { describe, test } from 'node:test';
import { section9Cases, section9Examples, section9LegacyVariants } from '../scripts/run-samples.ts';
import { readPublishedFile } from '../scripts/lib/sources.ts';
import { casesTsv, parseVectors, verificationCases } from '../scripts/lib/vectors.ts';

const CONTRACT = readPublishedFile('docs/receiving-webhooks.md');

describe('known-answer vectors', () => {
  test('givenReceiverContract_whenVectorsParsed_thenEveryValueFound', () => {
    // When
    const vectors = parseVectors(CONTRACT);

    // Then
    assert.match(vectors.k1Secret, /^whsec_[A-Za-z0-9+/]{43}=$/);
    assert.doesNotMatch(vectors.k1LegacySecret, /=/);
    assert.match(vectors.vectorASignature, /^v1,/);
    assert.match(vectors.vectorBBody, /^\{"eventId"/);
    assert.match(vectors.k2LegacySecret, /[-_]/);
    assert.equal(vectors.timestamp, '1735689600');
  });

  test('givenContractWithoutSection8_whenParsed_thenThrows', () => {
    assert.throws(() => parseVectors(CONTRACT.replace('## 8.', '## Eight.')), /no "## 8\." section/);
  });

  test('givenVectors_whenCasesBuilt_thenEveryCaseOfSection65IsPresentOnce', () => {
    // When
    const cases = verificationCases(parseVectors(CONTRACT));

    // Then
    const names = cases.map((entry) => entry.name);
    assert.equal(new Set(names).size, names.length);
    for (const required of ['givenVectorA_whenVerified_thenAccepted', 'givenTamperedBody_whenVerified_thenRejected',
      'givenTimestamp301SecondsOld_whenVerified_thenRejected', 'givenLegacyUrlSafeSecret_whenVerified_thenSameSignature']) {
      assert.ok(names.includes(required), required);
    }
    assert.ok(names.every((name) => /^given[A-Z]\w*_when[A-Z]\w*_then[A-Z]\w*$/.test(name)));
    assert.equal(casesTsv(cases).trim().split('\n').length, cases.length);
  });

  test('givenReceiverContract_whenSection9Read_thenOneExamplePerLanguageWithAClockParameter', () => {
    const examples = section9Examples(CONTRACT);
    assert.match(examples.java, /final class WebhookVerifier/);
    assert.match(examples.java, /String signatureHeader, Instant now\)/);
    assert.match(examples.node, /function verify\(secret, id, timestamp, rawBody, signatureHeader,\s+now = /);
    assert.match(examples.python, /def verify\([^)]*now: float \| None = None\)/);
  });

  test('givenSection9Language_whenCasesSelected_thenEveryCaseAndLegacyAlphabetOnlyForNode', () => {
    // Given
    const cases = verificationCases(parseVectors(CONTRACT));

    // When
    const node = section9Cases(cases, 'node');
    const java = section9Cases(cases, 'java');

    // Then: Node.js runs every case; Java and Python every case but the legacy-alphabet ones
    assert.deepEqual(node.map((entry) => entry.name), cases.map((entry) => entry.name));
    assert.deepEqual(java.map((entry) => entry.name), cases.filter((entry) => !entry.legacySecret).map((entry) => entry.name));
    assert.deepEqual(section9Cases(cases, 'python'), java);
    assert.ok(java.some((entry) => entry.name === 'givenNonAsciiDigitTimestamp_whenVerified_thenRejected'));
  });

  test('givenSection9Examples_whenLegacyAdviceApplied_thenOnlyTheSecretDecoderChanges', () => {
    // Given
    const examples = section9Examples(CONTRACT);

    // When
    const legacy = section9LegacyVariants(examples);

    // Then: the URL-safe decoders section 9 names, the signature still in the standard alphabet
    assert.equal(legacy.java, examples.java.replace('Base64.getDecoder()', 'Base64.getUrlDecoder()'));
    assert.match(legacy.java, /Base64\.getEncoder\(\)/);
    assert.match(legacy.python, /base64\.urlsafe_b64decode\(secret\.removeprefix\("whsec_"\) \+ "=" \* /);
    assert.match(legacy.python, /base64\.b64encode\(/);
    assert.throws(() => section9LegacyVariants({ ...examples, java: examples.java.replace('Base64.getDecoder()', 'decoder()') }),
      /the Java example must call Base64\.getDecoder\(\) exactly once/);
  });
});
