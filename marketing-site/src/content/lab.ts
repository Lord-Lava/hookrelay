// The signature lab on /playground/ (plan 10.3): its copy, its presets and the tolerance it checks.
// The presets are every published known-answer vector of docs/receiving-webhooks.md section 8 at
// MARKETING_CONTRACT_REF, read from the contract snapshot by the site's reader (src/content/vectors.ts),
// never retyped; test/signature-lab.test.ts checks that docs-site's parser
// (docs-site/scripts/lib/vectors.ts) reads the same values from the snapshot. The tolerance is read
// from section 6 of the same file. The algorithm's name stays out of the prose
// until the signing-scheme claim is published (the forbidden list's signing-scheme rule): the method
// is explained with published claims and the contract's own expression of the signed content.
import { claim, positioning, site, ui, type Copy } from './copy.ts';
import { contractFile } from './contract.ts';
import { publishedVectors, type PublishedVectors } from './vectors.ts';

const RECEIVER_CONTRACT = 'docs/receiving-webhooks.md';

/** The known-answer vectors of section 8. */
export function labVectors(markdown = contractFile(RECEIVER_CONTRACT)): PublishedVectors {
  return publishedVectors(markdown);
}

/** The timestamp tolerance of section 6 ("Reject a request when |now - webhook-timestamp| > N seconds"). */
export function toleranceSeconds(markdown = contractFile(RECEIVER_CONTRACT)): number {
  const match = /`\|now - webhook-timestamp\| > (\d+)` seconds/.exec(markdown);
  if (match?.[1] === undefined) throw new Error(`${RECEIVER_CONTRACT}: the timestamp tolerance of section 6 was not found`);
  return Number(match[1]);
}

/** The signed content as the contract writes it in section 5 (shown as an inline code token of the contract). */
export function signedContentExpression(markdown = contractFile(RECEIVER_CONTRACT)): string {
  const match = /Build the signed content as bytes: `([^`]+)`/.exec(markdown);
  if (match?.[1] === undefined) throw new Error(`${RECEIVER_CONTRACT}: the signed content of section 5 was not found`);
  return match[1];
}

const tolerance = toleranceSeconds();

export const signatureLab = {
  heading: positioning('Signed on every attempt. Verify with published test vectors.', 'attempt-resigned', 'secret-format'),
  title: ui('Signature lab'),
  tag: ui('Runs in this page'),
  privacy: site('This check runs in this page, with your browser’s own cryptography. Nothing you type is stored, logged or sent.'),
  warning: site('Use test keys only. Never paste a production signing secret into any web page.'),
  noScript: site('The interactive check needs JavaScript. Without it, this page shows the method above and vectors A and B.'),
  unsupported: site('This browser does not offer the cryptography the interactive check needs on this page. The method below and vectors A and B above still apply.'),
  presetsLegend: ui('Published vector'),
  presets: {
    a: ui('Vector A'),
    b: ui('Vector B'),
    k2: ui('Vector A, key K2'),
    k1Legacy: ui('Vector A, legacy spelling of K1'),
    k2Legacy: ui('Vector A, legacy spelling of K2'),
  },
  reset: ui('Reset'),
  requestTitle: ui('Request as received'),
  fields: {
    id: ui('webhook-id'),
    timestamp: ui('webhook-timestamp'),
    signature: ui('webhook-signature'),
    body: ui('Raw body'),
    secret: ui('Signing secret'),
  },
  bytes: ui('bytes'),
  lineEndings: site('Spaces and line endings are bytes too. This field keeps line breaks as LF only, so a body received with CRLF line endings has other bytes here.'),
  edited: ui('edited'),
  tamperLegend: ui('Change the request'),
  tamper: {
    byte: ui('Change one byte of the body'),
    pretty: ui('Pretty-print the body'),
    signature: ui('Change the signature'),
    id: ui('Change the webhook-id'),
    timestamp: ui(`Move the timestamp ${tolerance + 1} seconds later`),
  },
  clockLegend: ui('Check the timestamp against'),
  clock: {
    vector: ui('the vectors’ time'),
    device: ui('this device’s clock'),
  },
  traceTitle: ui('Signed content'),
  computedTitle: ui('Computed signature'),
  itemsTitle: ui('v1 items of the webhook-signature header'),
  item: {
    matches: ui('equals the computed signature'),
    differs: ui('differs'),
  },
  resultTitle: ui('Verification'),
  verdict: {
    accepted: ui('Accepted'),
    rejected: ui('Rejected'),
  },
  checks: {
    timestamp: {
      label: ui('Timestamp'),
      within: ui('Within the tolerance'),
      outside: ui('Outside the tolerance'),
      malformed: ui('Not a number of seconds'),
      skew: ui('Timestamp minus the clock, in seconds'),
    },
    secret: {
      label: ui('Secret'),
      valid: ui('A valid signing secret'),
      malformed: ui('Not a valid signing secret'),
    },
    signature: {
      label: ui('Signature'),
      match: ui('A v1 signature matches'),
      mismatch: ui('No v1 signature matches'),
      none: ui('No v1 item in the header'),
      unchecked: ui('Not computed without a valid secret'),
      items: ui('v1 items in the header'),
    },
  },
  whyTitle: ui('Why'),
  why: {
    accepted: site('The timestamp is within the tolerance, and a v1 item equals the signature computed from this signed content and this secret.'),
    outside: claim('timestamp-tolerance'),
    deviceClock: site('The published vectors were signed at a fixed time in the past, so this device’s clock puts them outside the tolerance.'),
    malformedTimestamp: site('This check, like the published samples, reads a webhook-timestamp only from the ASCII digits 0 to 9.'),
    secret: claim('secret-format'),
    noV1Item: claim('one-v1-item'),
    mismatch: site('The signature computed from this signed content and this secret equals none of the header’s v1 items.'),
    sameJson: site('The body still parses to the same JSON, but its bytes changed: the signed content holds the raw bytes, not the parsed JSON.'),
    edited: ui('Changed since the vector was loaded'),
  },
  methodTitle: ui('How the check works'),
  method: [
    { label: ui('Signed content'), text: null },
    { label: ui('Key'), text: claim('secret-format') },
    { label: ui('Header'), text: claim('one-v1-item') },
    { label: ui('Timestamp'), text: claim('timestamp-tolerance') },
  ] satisfies { label: Copy; text: Copy | null }[],
  listingTitle: ui('The published Node.js sample'),
  listingTag: ui('Documentation sample'),
};

export interface LabPreset {
  /** The value of the preset's radio button and of its data block on the page. */
  key: 'a' | 'b' | 'k2' | 'k1-legacy' | 'k2-legacy';
  label: Copy;
  secret: string;
  id: string;
  timestamp: string;
  body: string;
  signature: string;
}

/** Every published vector: A and B with K1, A with K2, and A with the legacy spellings of K1 and K2. */
export function labPresets(vectors: PublishedVectors = labVectors()): LabPreset[] {
  const shared = { id: vectors.id, timestamp: vectors.timestamp };
  const a = { ...shared, body: vectors.vectorABody };
  const p = signatureLab.presets;
  return [
    { key: 'a', label: p.a, ...a, secret: vectors.k1Secret, signature: vectors.vectorASignature },
    { key: 'b', label: p.b, ...shared, body: vectors.vectorBBody, secret: vectors.k1Secret, signature: vectors.vectorBSignature },
    { key: 'k2', label: p.k2, ...a, secret: vectors.k2Secret, signature: vectors.k2Signature },
    { key: 'k1-legacy', label: p.k1Legacy, ...a, secret: vectors.k1LegacySecret, signature: vectors.vectorASignature },
    { key: 'k2-legacy', label: p.k2Legacy, ...a, secret: vectors.k2LegacySecret, signature: vectors.k2Signature },
  ];
}
