// The known-answer vectors of docs/receiving-webhooks.md section 8, read from the contract itself
// (never from a copy; Section 6.5), and the verification cases every sample must pass: sections 5
// and 6 of the same contract (tolerance 300 s, a space-separated list, only `v1,` items count).
import { createHmac } from 'node:crypto';
import { codeBlocks, numberedSection } from './markdown.ts';

export interface Vectors {
  k1Secret: string;
  k1LegacySecret: string;
  k1Hex: string;
  id: string;
  timestamp: string;
  vectorABody: string;
  vectorASignature: string;
  vectorBBody: string;
  vectorBSignature: string;
  k2Secret: string;
  k2LegacySecret: string;
  k2Signature: string;
}

export interface VerificationCase {
  /** The test name, givenX_whenY_thenZ. */
  name: string;
  secret: string;
  id: string;
  timestamp: string;
  body: string;
  signatureHeader: string;
  now: number;
  expected: boolean;
  /** True when the case uses a legacy URL-safe secret (section 4). */
  legacySecret: boolean;
  /**
   * True for header-format cases that the contract's own section 9 examples do not check (a
   * non-ASCII timestamp); the published samples must reject them.
   */
  strictFormat?: boolean;
}

/** The v1 signature a secret gives a request, for cases the vectors do not cover. */
function sign(secret: string, id: string, timestamp: string, body: string): string {
  const key = Buffer.from(secret.slice('whsec_'.length), 'base64');
  return `v1,${createHmac('sha256', key).update(`${id}.${timestamp}.${body}`, 'utf8').digest('base64')}`;
}

function required(value: string | undefined, what: string): string {
  if (value === undefined || value === '') {
    throw new Error(`docs/receiving-webhooks.md section 8: ${what} not found`);
  }
  return value;
}

/** Parses section 8; throws when any vector value cannot be found, so a changed layout fails loudly. */
export function parseVectors(markdown: string): Vectors {
  const section = numberedSection(markdown, 8);
  if (section === null) {
    throw new Error('docs/receiving-webhooks.md has no "## 8." section');
  }
  const k1 = section.slice(section.indexOf('Key K1'), section.indexOf('**Vector A.**'));
  const vectorA = section.slice(section.indexOf('**Vector A.**'), section.indexOf('**Vector B.**'));
  const vectorB = section.slice(section.indexOf('**Vector B.**'), section.indexOf('**Legacy alphabet check.**'));
  const legacy = section.slice(section.indexOf('**Legacy alphabet check.**'), section.indexOf('Reproduce vector A'));
  const textBlock = (text: string, what: string) =>
    required(codeBlocks(text).find((block) => block.language === 'text')?.code, what);
  const secrets = (text: string) => [...text.matchAll(/`(whsec_[A-Za-z0-9+/=_-]+)`/g)].map((match) => match[1]);
  const signatures = (text: string) => [...text.matchAll(/`(v1,[A-Za-z0-9+/=]+)`/g)].map((match) => match[1]);
  const [k1Secret, k1LegacySecret] = secrets(k1);
  const [k2Secret, k2LegacySecret] = secrets(legacy);
  return {
    k1Hex: required(/hex `([0-9a-f]{64})`/.exec(k1)?.[1], 'the hex spelling of K1'),
    k1Secret: required(k1Secret, 'the K1 secret'),
    k1LegacySecret: required(k1LegacySecret, 'the legacy spelling of K1'),
    id: required(/`webhook-id` `([0-9a-f-]{36})`/.exec(section)?.[1], 'the webhook-id of the vectors'),
    timestamp: required(/`webhook-timestamp`\s+`(\d+)`/.exec(section)?.[1], 'the webhook-timestamp of the vectors'),
    vectorABody: textBlock(vectorA, 'the body of vector A'),
    vectorASignature: required(signatures(vectorA)[0], 'the signature of vector A'),
    vectorBBody: textBlock(vectorB, 'the body of vector B'),
    vectorBSignature: required(signatures(vectorB)[0], 'the signature of vector B'),
    k2Secret: required(k2Secret, 'the K2 standard secret'),
    k2LegacySecret: required(k2LegacySecret, 'the K2 legacy secret'),
    k2Signature: required(signatures(legacy)[0], 'the K2 signature'),
  };
}

function toFullWidth(digits: string): string {
  return [...digits].map((digit) => String.fromCodePoint(0xff10 + Number(digit))).join('');
}

/** The cases of Section 6.5 ("Verification tests"), built from the parsed vectors. */
export function verificationCases(vectors: Vectors): VerificationCase[] {
  const sentAt = Number(vectors.timestamp);
  const base = { id: vectors.id, timestamp: vectors.timestamp, now: sentAt, legacySecret: false };
  const a = { ...base, secret: vectors.k1Secret, body: vectors.vectorABody, signatureHeader: vectors.vectorASignature };
  const validItem = vectors.vectorASignature;
  const signatureOnly = validItem.slice('v1,'.length);
  return [
    { ...a, name: 'givenVectorA_whenVerified_thenAccepted', expected: true },
    { ...base, name: 'givenVectorB_whenVerified_thenAccepted', secret: vectors.k1Secret, body: vectors.vectorBBody,
      signatureHeader: vectors.vectorBSignature, expected: true },
    { ...a, name: 'givenLegacyUrlSafeSecret_whenVerified_thenSameSignature', secret: vectors.k1LegacySecret,
      legacySecret: true, expected: true },
    { ...a, name: 'givenK2StandardSecret_whenVerified_thenK2SignatureAccepted', secret: vectors.k2Secret,
      signatureHeader: vectors.k2Signature, expected: true },
    { ...a, name: 'givenK2LegacyUrlSafeSecret_whenVerified_thenSameSignature', secret: vectors.k2LegacySecret,
      signatureHeader: vectors.k2Signature, legacySecret: true, expected: true },
    { ...a, name: 'givenTamperedBody_whenVerified_thenRejected', body: vectors.vectorABody.replace('{}', '{"x":1}'),
      expected: false },
    { ...a, name: 'givenWrongSecret_whenVerified_thenRejected', secret: vectors.k2Secret, expected: false },
    { ...a, name: 'givenTimestamp301SecondsOld_whenVerified_thenRejected', now: sentAt + 301, expected: false },
    { ...a, name: 'givenTimestamp301SecondsAhead_whenVerified_thenRejected', now: sentAt - 301, expected: false },
    { ...a, name: 'givenTimestamp300SecondsOld_whenVerified_thenAccepted', now: sentAt + 300, expected: true },
    { ...a, name: 'givenSignatureWithoutVersionPrefix_whenVerified_thenRejected', signatureHeader: signatureOnly,
      expected: false },
    { ...a, name: 'givenOneValidItemAmongInvalidOnes_whenVerified_thenAccepted',
      signatureHeader: `v1,${'A'.repeat(43)}= v2,${signatureOnly} ${validItem} v1,invalid`, expected: true },
    { ...a, name: 'givenOnlyUnknownVersionItem_whenVerified_thenRejected', signatureHeader: `v2,${signatureOnly}`,
      expected: false },
    // A shell glob in the header must not be expanded against files (the shell harness creates a
    // file whose path the glob would match and that spells the valid signature).
    { ...a, name: 'givenGlobPatternSignature_whenVerified_thenRejected',
      signatureHeader: `${validItem.slice(0, validItem.lastIndexOf('/') + 1)}*`, expected: false },
    // Full-width digits: some parsers read them as a number. Correctly signed, still not a timestamp.
    { ...a, name: 'givenNonAsciiDigitTimestamp_whenVerified_thenRejected', strictFormat: true,
      timestamp: toFullWidth(vectors.timestamp),
      signatureHeader: sign(vectors.k1Secret, vectors.id, toFullWidth(vectors.timestamp), vectors.vectorABody), expected: false },
  ];
}

/**
 * The cases as tab-separated lines for the language harnesses: name, secret, id, timestamp,
 * base64 body, signature header, now, expected (true/false). No field contains a tab.
 */
export function casesTsv(cases: readonly VerificationCase[]): string {
  return cases.map((entry) => [entry.name, entry.secret, entry.id, entry.timestamp,
    Buffer.from(entry.body, 'utf8').toString('base64'), entry.signatureHeader, String(entry.now),
    String(entry.expected)].join('\t')).join('\n') + '\n';
}
