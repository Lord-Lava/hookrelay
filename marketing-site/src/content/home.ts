// Every sentence of the homepage that is not a claim rendered verbatim, with the published claims of
// docs-site/claims.json that support it (plan A.3.1, COPY-3). test/copy.test.ts fails when a factual
// entry names no claim or an unknown or unpublished one. Kinds:
// - fact: a product statement; `claims` lists every claim it rests on.
// - positioning: a heading or framing line that states no product fact of its own; `claims` lists
//   the claims its section proves (the independent review checks that it promises nothing more).
// - programme: a statement about the private-beta programme, owned by the maintainer, not by the
//   product contract (plan ledger E6); listed in the hand-over for the register.
// - interface: labels and captions that state no fact.
import { brand } from '../config/site.ts';

export type Kind = 'fact' | 'positioning' | 'programme' | 'interface';

export interface Copy {
  readonly text: string;
  readonly kind: Kind;
  readonly claims: readonly string[];
}

const fact = (text: string, ...ids: string[]): Copy => ({ text, kind: 'fact', claims: ids });
const positioning = (text: string, ...ids: string[]): Copy => ({ text, kind: 'positioning', claims: ids });
const programme = (text: string): Copy => ({ text, kind: 'programme', claims: [] });
const ui = (text: string): Copy => ({ text, kind: 'interface', claims: [] });

const product = brand.productName;

export const hero = {
  headline: positioning('Build your product. Not its webhook infrastructure.',
    'accepted-is-durable', 'retry-intervals', 'dead-letter-when', 'replay-new-cycle', 'at-least-once'),
  // Maintainer direction 2026-12-15, section 2, verbatim. "replayable failures" is broader than
  // replay-conditions (only dead-lettered deliveries); an open question in the Stage 1 report.
  lede: fact('One API for durable event ingestion, signed webhook delivery, automatic retries and replayable failures.',
    'accepted-is-durable', 'attempt-resigned', 'retry-schedule', 'retried-outcomes', 'replay-new-cycle', 'replay-conditions'),
  note: programme('Private beta, by invitation. Joining does not grant access.'),
} as const;

export const lifecycle = {
  figureLabel: ui('Figure 1'),
  title: ui('The life of one event'),
  tag: ui('Illustrative'),
  description: fact(
    `One event from your app is accepted by ${product}, committed to PostgreSQL and answered with 202. ` +
      'Fan-out creates a delivery for each of three subscribed endpoints, and each attempt is signed. ' +
      'Endpoint A answers 200 and is delivered. Endpoint B answers 503 and times out, is retried after about 10 seconds ' +
      'and about 1 minute, and answers 200 to the third attempt. Endpoint C answers 410 and is dead-lettered; ' +
      'you replay it, and in the new cycle it answers 200.',
    'accepted-is-durable', 'subscription-fanout', 'attempt-resigned', 'only-2xx-delivered', 'retried-outcomes',
    'retry-intervals', 'dead-letter-when', 'replay-new-cycle'),
  caption: fact('Illustrative final frame of documented behaviour. Time is compressed, and endpoints may receive their deliveries in any order.',
    'no-ordering'),
  legend: ui('Delivered, retry scheduled, dead-lettered'),
  steps: [
    fact('Your app sends one event, with an idempotency key.', 'idempotency-window'),
    fact(`${product} writes the event and its intent to publish it to PostgreSQL in one transaction.`, 'accepted-is-durable'),
    fact('Only then does it answer 202 Accepted: stored, not yet delivered.', 'accepted-is-durable'),
    fact('Fan-out creates one delivery for each endpoint subscribed to the event type.', 'subscription-fanout'),
    fact('Each attempt is signed afresh, with a new webhook-timestamp.', 'attempt-resigned'),
    fact('Endpoint A answers 200: delivered. B answers 503: retried. C answers 410, a failure that sending again cannot fix, so it is dead-lettered at once.',
      'only-2xx-delivered', 'retried-outcomes', 'dead-letter-when'),
    fact('About 10 seconds later B’s second attempt times out, so it is retried again.', 'retry-intervals', 'retried-outcomes'),
    fact('About a minute later the third attempt carries the same webhook-id and body; B answers 200.', 'retry-intervals', 'same-webhook-id'),
    fact('Later, you replay C’s dead letter. A new cycle starts with the same webhook-id, and C answers 200.', 'replay-new-cycle', 'same-webhook-id'),
  ],
  transcriptToggle: ui('Show the steps as text'),
  /** Annotations drawn in the figure. */
  labels: [
    fact('A 202 means stored, not yet delivered.', 'accepted-is-durable'),
    fact('202 Accepted, only after the commit', 'accepted-is-durable'),
    fact('Every delivery’s history lives as long as its event.', 'history-lifetime'),
    fact('durable store, one transaction', 'accepted-is-durable'),
    ui('Your system; the product; endpoints; signed attempts; outcome (region labels)'),
    fact('fan-out: one delivery per subscribed endpoint, every attempt signed afresh', 'subscription-fanout', 'attempt-resigned'),
    fact('≈10 s, ≈1 min (the waits before the second and third attempts)', 'retry-intervals'),
    fact('same webhook-id', 'same-webhook-id'),
    fact('replay, cycle 1', 'replay-new-cycle', 'cycles'),
  ],
} as const;

export const acceptance = {
  chapter: ui('Acceptance'),
  heading: positioning('Accepted means committed.', 'accepted-is-durable'),
  // The lead is the claim accepted-is-durable, rendered verbatim (ClaimText).
  leadClaim: 'accepted-is-durable',
  specs: [
    { label: ui('Repeat a request safely'), claim: 'idempotency-window' },
    { label: ui('When the answer goes missing'), claim: 'sender-unknown-outcome' },
    { label: ui('No commit, no 202'), claim: 'sender-503-not-stored' },
  ],
  figureLabel: ui('Figure 2'),
  figureTitle: ui('Where the 202 comes from'),
  figureDescription: fact(
    'Your app sends POST /v1/events. The API validates the request, writes the event and its intent to publish it ' +
      'in one PostgreSQL transaction and commits it. Only after the commit does it answer 202 Accepted. Deliveries to your endpoints begin later.',
    'accepted-is-durable'),
  commitNote: fact('Deliveries to your endpoints come after the commit.', 'accepted-is-durable'),
  figureSteps: ui('validate, write event, write publish intent, commit, 202 Accepted'),
  listingLabel: ui('Listing 1'),
  listingTitle: ui('Send an event'),
  listingSource: ui('Excerpt of the documentation sample send-event.sh'),
  responseTitle: ui('Response'),
  responseTag: ui('Illustrative values'),
} as const;

/** Every copy entry of the page, for the claims-map test. */
export const homeCopy: readonly Copy[] = [
  ...Object.values(hero),
  ...Object.values(lifecycle).flatMap((value) => (Array.isArray(value) ? value : [value])).filter(isCopy),
  ...Object.values(acceptance).flatMap((value) => (Array.isArray(value) ? value.map((spec) => spec.label) : [value])).filter(isCopy),
];

/** Claim ids rendered verbatim through ClaimText on the page. */
export const homeClaimTexts: readonly string[] = [acceptance.leadClaim, ...acceptance.specs.map((spec) => spec.claim)];

function isCopy(value: unknown): value is Copy {
  return typeof value === 'object' && value !== null && 'text' in value && 'kind' in value;
}
