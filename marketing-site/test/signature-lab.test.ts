// The signature lab (plan 10.3; maintainer authorisation of 2026-12-15, section 12): the check the
// lab runs in the browser (src/scripts/signature-verify.ts, WebCrypto) is the one these tests run.
// Every published known-answer vector of docs/receiving-webhooks.md section 8 at
// MARKETING_CONTRACT_REF, read from the contract snapshot (docs-site's parser must read the same
// values), must verify;
// the verification cases docs-site runs every published sample against must give the same verdicts
// here and in the contract's own Node.js sample; each change of the request must fail for the reason
// the contract gives.
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import path from 'node:path';
import { pathToFileURL } from 'node:url';
import { test } from 'node:test';
import { parseVectors, verificationCases } from '../../docs-site/scripts/lib/vectors.ts';
import { claimText } from '../src/content/claims.ts';
import { contractFile } from '../src/content/contract.ts';
import { labPresets, labVectors, signatureLab, toleranceSeconds } from '../src/content/lab.ts';
import { vectorA, vectorB } from '../src/content/vectors.ts';
import {
  computeSignature, constantTimeEqual, decodeSecret, sameJson, signedContent, tamper, v1Signatures, verifyRequest,
  type LabRequest,
} from '../src/scripts/signature-verify.ts';

const SITE = path.resolve(import.meta.dirname, '..');
const tolerance = toleranceSeconds();
const vectors = labVectors();
const sentAt = Number(vectors.timestamp);
const presetA = labPresets().find((preset) => preset.key === 'a')!;
const requestA: LabRequest = { secret: presetA.secret, id: presetA.id, timestamp: presetA.timestamp, body: presetA.body, signatureHeader: presetA.signature };
const atVectorTime = { now: sentAt, tolerance };
const hexBytes = (hex: string): Buffer => Buffer.from(hex, 'hex');

// ==================== PUBLISHED VECTORS ====================

test('givenReceiverContract_whenToleranceRead_thenItIsTheNumberOfThePublishedClaim', () => {
  assert.equal(tolerance, 300);
  assert.match(claimText('timestamp-tolerance'), new RegExp(`by more than ${tolerance} seconds`));
});

test('givenContractSnapshot_whenVectorsParsedWithTheDocsSiteParser_thenTheyAgreeWithTheSiteReader', () => {
  assert.deepEqual(vectors, parseVectors(contractFile('docs/receiving-webhooks.md')));
  const a = vectorA();
  const b = vectorB();
  assert.deepEqual([vectors.k1Secret, vectors.id, vectors.timestamp, vectors.vectorABody, vectors.vectorASignature],
    [a.secret, a.id, a.timestamp, a.body, a.signature]);
  assert.deepEqual([vectors.vectorBBody, vectors.vectorBSignature], [b.body, b.signature]);
});

test('givenLabPresets_whenListed_thenEveryPublishedVectorIsOneOfThemExactlyAsPublished', () => {
  const presets = labPresets();
  assert.deepEqual(presets.map((preset) => preset.key), ['a', 'b', 'k2', 'k1-legacy', 'k2-legacy']);
  const section = contractFile('docs/receiving-webhooks.md');
  for (const preset of presets) {
    for (const value of [preset.secret, preset.id, preset.timestamp, preset.body, preset.signature]) {
      assert.equal(section.includes(value), true, `${preset.key}: ${value} is not in the receiver contract`);
    }
  }
});

for (const preset of labPresets()) {
  test(`givenPublishedVector_${preset.key}_whenVerifiedAtItsTime_thenAcceptedWithTheExpectedSignature`, async () => {
    const result = await verifyRequest({ secret: preset.secret, id: preset.id, timestamp: preset.timestamp, body: preset.body,
      signatureHeader: preset.signature }, atVectorTime);
    assert.deepEqual([result.accepted, result.timestamp, result.secret, result.signature], [true, 'within', 'valid', 'match']);
    assert.equal(result.computed, preset.signature);
  });
}

test('givenLegacyAndStandardSpellings_whenDecoded_thenTheSameThirtyTwoKeyBytes', () => {
  const k1 = decodeSecret(vectors.k1Secret);
  assert.equal(k1?.length, 32);
  assert.equal(Buffer.from(k1!).toString('hex'), vectors.k1Hex);
  assert.deepEqual(decodeSecret(vectors.k1LegacySecret), k1);
  assert.deepEqual(decodeSecret(vectors.k2LegacySecret), decodeSecret(vectors.k2Secret));
});

test('givenVectorA_whenSignedContentBuilt_thenIdDotTimestampDotRawBodyInUtf8', () => {
  assert.equal(Buffer.from(signedContent(vectors.id, vectors.timestamp, vectors.vectorABody)).toString('utf8'),
    `${vectors.id}.${vectors.timestamp}.${vectors.vectorABody}`);
  assert.equal(signedContent('i', '1', 'é').length, 'i.1.'.length + 2);
});

test('givenVectorAKey_whenSigned_thenTheOpenSslResultOfTheContract', async () => {
  const signature = await computeSignature(decodeSecret(vectors.k1Secret)!, signedContent(vectors.id, vectors.timestamp, vectors.vectorABody));
  assert.equal(signature, vectors.vectorASignature);
  assert.ok(contractFile('docs/receiving-webhooks.md').includes(`# ${signature.slice(3)}`), `the contract shows # ${signature.slice(3)}`);
});

// ==================== CONTRACT VERIFICATION CASES ====================

const cases = verificationCases(vectors);

for (const entry of cases) {
  test(`givenContractCase_${entry.name}_whenVerifiedByTheLab_thenVerdictAsPublished`, async () => {
    const result = await verifyRequest({ secret: entry.secret, id: entry.id, timestamp: entry.timestamp, body: entry.body,
      signatureHeader: entry.signatureHeader }, { now: entry.now, tolerance });
    assert.equal(result.accepted, entry.expected);
  });
}

test('givenEveryContractCase_whenVerifiedByThePublishedNodeSample_thenTheLabGivesTheSameVerdict', async () => {
  const sample = await import(pathToFileURL(path.join(SITE, 'contract', 'docs-site__samples__node__verify.mjs')).href) as {
    verify: (secret: string, id: string, timestamp: string, rawBody: Buffer, header: string, now: number) => boolean;
  };
  for (const entry of cases) {
    const lab = await verifyRequest({ secret: entry.secret, id: entry.id, timestamp: entry.timestamp, body: entry.body,
      signatureHeader: entry.signatureHeader }, { now: entry.now, tolerance });
    assert.equal(lab.accepted, sample.verify(entry.secret, entry.id, entry.timestamp, Buffer.from(entry.body, 'utf8'), entry.signatureHeader, entry.now), entry.name);
  }
});

// ==================== CHANGED REQUESTS AND THEIR REASONS ====================

test('givenVectorA_whenVerifiedAtVectorTime_thenAcceptedWithOneV1Item', async () => {
  const result = await verifyRequest(requestA, atVectorTime);
  assert.equal(result.accepted, true);
  assert.equal(result.v1Items, 1);
  assert.equal(result.skewSeconds, 0);
  assert.equal(result.signedBytes, `${vectors.id}.${vectors.timestamp}.${vectors.vectorABody}`.length);
  assert.equal(result.bodyBytes, vectors.vectorABody.length);
});

test('givenBodyChangedByOneByte_whenVerified_thenSignatureMismatchOnly', async () => {
  const body = tamper.oneByte(requestA.body);
  assert.equal(body.length, requestA.body.length);
  assert.equal([...body].filter((character, index) => character !== requestA.body[index]).length, 1);
  const result = await verifyRequest({ ...requestA, body }, atVectorTime);
  assert.deepEqual([result.accepted, result.timestamp, result.secret, result.signature], [false, 'within', 'valid', 'mismatch']);
});

test('givenPrettyPrintedBody_whenVerified_thenSameJsonButMismatch', async () => {
  const body = tamper.prettyPrint(requestA.body);
  assert.notEqual(body, requestA.body);
  assert.equal(sameJson(body, requestA.body), true);
  const result = await verifyRequest({ ...requestA, body }, atVectorTime);
  assert.equal(result.signature, 'mismatch');
});

test('givenChangedSignature_whenVerified_thenSignatureMismatch', async () => {
  const signatureHeader = tamper.signature(requestA.signatureHeader);
  assert.notEqual(signatureHeader, requestA.signatureHeader);
  assert.equal(signatureHeader.length, requestA.signatureHeader.length);
  const result = await verifyRequest({ ...requestA, signatureHeader }, atVectorTime);
  assert.deepEqual([result.accepted, result.signature], [false, 'mismatch']);
});

test('givenChangedWebhookId_whenVerified_thenSignatureMismatch', async () => {
  const id = tamper.webhookId(requestA.id);
  assert.notEqual(id, requestA.id);
  const result = await verifyRequest({ ...requestA, id }, atVectorTime);
  assert.deepEqual([result.accepted, result.timestamp, result.signature], [false, 'within', 'mismatch']);
});

test('givenTimestampMovedPastTheTolerance_whenVerified_thenOutsideToleranceAndMismatch', async () => {
  const timestamp = tamper.laterTimestamp(requestA.timestamp, tolerance);
  assert.equal(Number(timestamp), sentAt + tolerance + 1);
  const result = await verifyRequest({ ...requestA, timestamp }, atVectorTime);
  assert.deepEqual([result.accepted, result.timestamp, result.signature, result.skewSeconds], [false, 'outside', 'mismatch', tolerance + 1]);
});

test('givenVectorAgainstDeviceClock_whenVerified_thenOutsideToleranceButSignatureMatches', async () => {
  const result = await verifyRequest(requestA, { now: sentAt + 86_400 * 365, tolerance });
  assert.deepEqual([result.accepted, result.timestamp, result.signature], [false, 'outside', 'match']);
});

test('givenToleranceBoundary_whenVerified_thenExactlyToleranceAcceptedAndOneMoreRejected', async () => {
  for (const [offset, expected] of [[tolerance, 'within'], [-tolerance, 'within'], [tolerance + 1, 'outside'], [-tolerance - 1, 'outside']] as const) {
    const result = await verifyRequest(requestA, { now: sentAt + offset, tolerance });
    assert.equal(result.timestamp, expected, `offset ${offset}`);
  }
});

for (const timestamp of ['', ' 1735689600', '1735689600 ', '+1735689600', '-1', '1.5', '1e9', '１７３５６８９６００']) {
  test(`givenTimestamp_${JSON.stringify(timestamp)}_whenVerified_thenNotANumberOfSeconds`, async () => {
    const result = await verifyRequest({ ...requestA, timestamp }, atVectorTime);
    assert.deepEqual([result.accepted, result.timestamp, result.skewSeconds], [false, 'malformed', null]);
  });
}

const vectorASignature = vectors.vectorASignature.slice('v1,'.length);
for (const [label, header] of [['empty', ''], ['without a version', vectorASignature], ['unknown version only', `v2,${vectorASignature}`],
  ['upper-case version', `V1,${vectorASignature}`], ['version split by a space', 'v1 ,x']] as const) {
  test(`givenHeader_${label.replaceAll(' ', '-')}_whenVerified_thenNoV1Item`, async () => {
    const result = await verifyRequest({ ...requestA, signatureHeader: header }, atVectorTime);
    assert.deepEqual([result.accepted, result.signature, result.v1Items], [false, 'no-v1-item', 0]);
  });
}

test('givenValidItemAmongUnknownAndInvalidItems_whenVerified_thenAcceptedAndEveryV1ItemCounted', async () => {
  const signature = requestA.signatureHeader.slice(3);
  const header = `v2,${signature} v1,${'A'.repeat(43)}= ${requestA.signatureHeader} v1,invalid`;
  assert.deepEqual(v1Signatures(header), [`${'A'.repeat(43)}=`, signature, 'invalid']);
  const result = await verifyRequest({ ...requestA, signatureHeader: header }, atVectorTime);
  assert.deepEqual([result.accepted, result.v1Items], [true, 3]);
});

test('givenItemsSeparatedByTabOrTwoSpaces_whenSplit_thenOnlySingleSpacesSeparate', () => {
  assert.deepEqual(v1Signatures('v1,a\tv1,b'), ['a\tv1,b']);
  assert.deepEqual(v1Signatures('v1,a  v1,b'), ['a', 'b']);
});

// Malformed secrets, each derived from the published test keys (no secret-shaped literal in the source).
const k1Encoded = vectors.k1Secret.slice('whsec_'.length);
for (const [label, secret] of [
  ['empty', ''], ['without the prefix', k1Encoded], ['with an upper-case prefix', `WHSEC_${k1Encoded}`], ['the prefix only', 'whsec_'],
  ['31 bytes', `whsec_${Buffer.from(hexBytes(vectors.k1Hex).subarray(1)).toString('base64')}`],
  ['33 bytes', `whsec_${Buffer.concat([hexBytes(vectors.k1Hex), Buffer.from([0x21])]).toString('base64')}`],
  ['a trailing space', `${vectors.k1Secret} `], ['too much padding', `${vectors.k1Secret}=`],
  ['padding inside', `whsec_${k1Encoded.slice(0, -2)}=${k1Encoded.slice(-2, -1)}`],
  ['both alphabets', vectors.k2Secret.replace('/', '_')], ['a character of neither alphabet', `${vectors.k1LegacySecret}!`],
] as const) {
  test(`givenSecret_${label.replaceAll(' ', '-')}_whenVerified_thenMalformedAndNoSignatureComputed`, async () => {
    assert.equal(decodeSecret(secret), null);
    const result = await verifyRequest({ ...requestA, secret }, atVectorTime);
    assert.deepEqual([result.accepted, result.secret, result.signature, result.computed], [false, 'malformed', 'not-computed', null]);
  });
}

test('givenWrongButWellFormedSecret_whenVerified_thenMismatch', async () => {
  const result = await verifyRequest({ ...requestA, secret: vectors.k2Secret }, atVectorTime);
  assert.deepEqual([result.secret, result.signature], ['valid', 'mismatch']);
});

test('givenStrings_whenComparedWithoutEarlyExit_thenEqualOnlyWhenIdentical', () => {
  assert.equal(constantTimeEqual('abc', 'abc'), true);
  assert.equal(constantTimeEqual('abc', 'abd'), false);
  assert.equal(constantTimeEqual('abc', 'ab'), false);
  assert.equal(constantTimeEqual('', ''), true);
  assert.equal(constantTimeEqual('ab', 'abc'), false);
});

// ==================== CHANGES ARE DETERMINISTIC ====================

test('givenEveryPreset_whenChangedTwice_thenSameChangedResult', () => {
  for (const preset of labPresets()) {
    assert.equal(tamper.oneByte(preset.body), tamper.oneByte(preset.body));
    assert.equal(tamper.signature(preset.signature), tamper.signature(preset.signature));
    assert.notEqual(tamper.oneByte(preset.body), preset.body);
    assert.notEqual(tamper.signature(preset.signature), preset.signature);
    assert.notEqual(tamper.prettyPrint(preset.body), preset.body);
  }
});

test('givenEdgeInputs_whenChanged_thenOneCharacterChangesOrTheInputIsKept', () => {
  assert.equal(tamper.oneByte('{}'), '{ ');
  assert.equal(tamper.oneByte('{ '), '{_');
  assert.equal(tamper.oneByte(''), ' ');
  assert.equal(tamper.oneByte('z'), 'a');
  assert.equal(tamper.oneByte('9'), '0');
  assert.equal(tamper.oneByte('Z'), 'A');
  assert.equal(tamper.prettyPrint('not json'), 'not json\n');
  assert.equal(tamper.signature('no item'), 'no item');
  assert.equal(tamper.laterTimestamp('soon', tolerance), 'soon');
});

test('givenVectorBTamperedByOneByte_whenVerified_thenSignatureMismatch', async () => {
  const b = labPresets().find((preset) => preset.key === 'b')!;
  const body = tamper.oneByte(b.body);
  assert.equal([...body].filter((character, index) => character !== b.body[index]).length, 1);
  const result = await verifyRequest({ secret: b.secret, id: b.id, timestamp: b.timestamp, body, signatureHeader: b.signature }, atVectorTime);
  assert.deepEqual([result.accepted, result.timestamp, result.signature], [false, 'within', 'mismatch']);
});

test('givenJsonTexts_whenCompared_thenSameJsonIgnoresWhitespaceAndMemberOrderOnly', () => {
  assert.equal(sameJson('{"a":1,"b":[1,2]}', '{ "b": [1, 2], "a": 1 }'), true);
  assert.equal(sameJson('{"a":1}', '{"a":2}'), false);
  assert.equal(sameJson('[1,2]', '[2,1]'), false);
  assert.equal(sameJson('{"a":1}', 'not json'), false);
  assert.equal(sameJson('{"a":{}}', '{"a":[]}'), false);
});

// ==================== COPY AND PRIVACY ====================

test('givenLabCopy_whenTheChangeLabelsAreRead_thenTheToleranceComesFromTheContract', () => {
  assert.equal(signatureLab.tamper.timestamp.text, `Move the timestamp ${tolerance + 1} seconds later`);
});

test('givenLabModules_whenRead_thenNoNetworkStorageLoggingOrDynamicCode', () => {
  for (const file of ['src/scripts/signature-verify.ts', 'src/scripts/signature-lab.ts']) {
    const source = readFileSync(path.join(SITE, file), 'utf8');
    for (const pattern of [/\bfetch\s*\(/, /XMLHttpRequest/, /WebSocket/, /EventSource/, /sendBeacon/, /localStorage/, /sessionStorage/,
      /indexedDB/, /document\.cookie/, /\bconsole\./, /\beval\s*\(/, /new Function/, /\bimport\s*\(/, /history\.(?:push|replace)State/,
      /location\.(?:hash|search|href)\s*=/, /postMessage/, /caches\./, /navigator\.serviceWorker/]) {
      assert.equal(pattern.test(source), false, `${file} uses ${pattern}`);
    }
  }
});
