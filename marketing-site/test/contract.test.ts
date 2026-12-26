// The contract snapshot (contract/, MARKETING_CONTRACT_REF): the site reads claims, samples and
// vectors only from files whose SHA-256 the manifest records for the tag of contract-ref.json.
import assert from 'node:assert/strict';
import { cpSync, mkdtempSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import path from 'node:path';
import { test } from 'node:test';
import { CONTRACT_DIR, loadRef, localName, manifestProblems } from '../scripts/sync-contract.ts';
import { vectorA } from '../src/content/vectors.ts';

test('givenCommittedSnapshot_whenVerified_thenEveryFileMatchesTheManifestOfTheRef', () => {
  assert.deepEqual(manifestProblems(), []);
  assert.match(loadRef().ref, /^v\d+\.\d+\.\d+$/);
});

test('givenEditedContractFile_whenVerified_thenMismatchReported', () => {
  const copy = mkdtempSync(path.join(tmpdir(), 'contract-'));
  cpSync(CONTRACT_DIR, copy, { recursive: true });
  writeFileSync(path.join(copy, localName('docs-site/claims.json')), '{"claims": []}\n');
  assert.deepEqual(manifestProblems(copy), ['docs-site/claims.json: content differs from the manifest']);
});

test('givenReceiverContract_whenVectorARead_thenItMatchesTheHmacOfItsInputs', async () => {
  const { createHmac } = await import('node:crypto');
  const vector = vectorA();
  const key = Buffer.from(vector.secret.slice('whsec_'.length), 'base64');
  const mac = createHmac('sha256', key).update(`${vector.id}.${vector.timestamp}.${vector.body}`).digest('base64');
  assert.equal(`v1,${mac}`, vector.signature);
});
