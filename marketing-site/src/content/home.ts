// The homepage copy (plan 6.3; maintainer direction and design feedback of 2026-12-15). Each entry
// names the published claims it rests on; see src/content/copy.ts for the kinds.
import { brand } from '../config/site.ts';
import { claim, fact, positioning, programme, site, ui } from './copy.ts';

const product = brand.productName;

export const hero = {
  category: positioning('Outbound webhook infrastructure', 'subscription-fanout', 'attempt-resigned'),
  headline: positioning('Build your product. Not its webhook infrastructure.',
    'accepted-is-durable', 'retry-intervals', 'dead-letter-when', 'replay-new-cycle', 'at-least-once'),
  lede: fact('One API for durable events, signed webhook delivery, automatic retries and dead-letter replay.',
    'accepted-is-durable', 'attempt-resigned', 'retry-schedule', 'replay-new-cycle', 'replay-conditions'),
  access: programme('access-line'),
  secondary: ui('Explore the playground'),
} as const;

/** Figure 1, the delivery lifecycle (static final frame; MW.3 animates it). */
export const lifecycle = {
  figureLabel: ui('Figure 1'),
  title: ui('The life of one event'),
  tag: ui('Illustrative'),
  detailsToggle: ui('Show technical details'),
  description: fact(
    `Your app sends one event. ${product} commits the event and its intent to publish it to PostgreSQL in one transaction, ` +
      'then answers 202 Accepted. Later, fan-out creates one delivery for each of three subscribed endpoints, and every attempt is signed. ' +
      'Endpoint A succeeds on the first attempt. Endpoint B fails twice, is retried automatically and succeeds on the third attempt. ' +
      'Endpoint C fails permanently and is dead-lettered. You replay it by hand, which starts a new cycle, and in this example the new cycle succeeds.',
    'accepted-is-durable', 'subscription-fanout', 'attempt-resigned', 'retried-outcomes', 'retry-intervals', 'dead-letter-when',
    'replay-new-cycle', 'cycles'),
  caption: fact('Illustrative final frame of documented behaviour, not a product screen. Endpoints may receive their deliveries in any order, '
    + 'and a 202 does not mean any endpoint has been called.', 'no-ordering', 'accepted-is-durable'),
  steps: [
    fact('Your app sends one event, with an idempotency key.', 'idempotency-window'),
    fact(`${product} commits the event and its intent to publish it to PostgreSQL in one transaction, and only then answers 202 Accepted: stored, not yet delivered.`,
      'accepted-is-durable'),
    fact('Later, fan-out creates one delivery for each enabled endpoint subscribed to the event type, and every attempt is signed afresh.',
      'subscription-fanout', 'attempt-resigned'),
    fact('Endpoint A answers 200: delivered. Endpoint B answers 503 and then times out: both are retried, about 10 seconds and then about 1 minute later, '
      + 'and the third attempt, with the same webhook-id, gets 200. Endpoint C answers 410, a failure that sending again cannot fix, so its delivery is dead-lettered at once.',
    'only-2xx-delivered', 'retried-outcomes', 'retry-intervals', 'same-webhook-id', 'dead-letter-when'),
    fact('You replay C’s dead-lettered delivery. Replay is never automatic: it opens a new cycle with the same webhook-id, '
      + 'and the earlier cycle and its attempts are kept. In this example the new cycle gets 200; a replay can fail again.',
    'replay-new-cycle', 'replay-conditions', 'same-webhook-id', 'cycles'),
  ],
  transcriptToggle: ui('Show the steps as text'),
  labels: {
    yourSystem: ui('Your system'),
    productRegion: ui(product),
    endpoints: ui('Endpoints'),
    outcome: ui('Outcome'),
    yourApp: ui('Your app'),
    post: ui('POST /v1/events'),
    accept: ui('Accept'),
    validate: ui('validate, commit'),
    accepted: fact('202 Accepted', 'accepted-is-durable'),
    storedNote1: fact('A 202 means stored,', 'accepted-is-durable'),
    storedNote2: fact('not yet delivered.', 'accepted-is-durable'),
    postgres: ui('PostgreSQL'),
    atAcceptance: fact('At acceptance, one transaction', 'accepted-is-durable'),
    event: ui('event'),
    publishIntent: ui('publish intent'),
    later: fact('Later, as delivery runs', 'accepted-is-durable', 'history-lifetime'),
    deliveries: ui('deliveries, attempts, cycles'),
    fanOut: fact('fan-out', 'subscription-fanout'),
    signed: fact('signed attempts', 'attempt-resigned'),
    endpointA: ui('Endpoint A'),
    endpointB: ui('Endpoint B'),
    endpointC: ui('Endpoint C'),
    delivered: ui('Delivered'),
    deadLettered: ui('Dead-lettered'),
    retryScheduled: ui('Retry scheduled'),
    cycle0: fact('cycle 0', 'cycles'),
    replayCycle1: fact('you replay: cycle 1', 'replay-new-cycle', 'cycles'),
    cycle1Delivered: fact('Delivered, cycle 1', 'replay-new-cycle', 'cycles'),
    code200: ui('200'),
    code503: ui('503'),
    timeout: ui('timeout'),
    code410: ui('410'),
    wait10s: fact('≈10 s', 'retry-intervals'),
    wait1min: fact('≈1 min', 'retry-intervals'),
    sameId: fact('same webhook-id', 'same-webhook-id'),
    deadLetterKept: fact('kept, with its attempts', 'replay-new-cycle', 'history-lifetime'),
  },
} as const;

export const whyBuy = {
  heading: positioning('Sending a webhook is one HTTP request. Delivering it reliably is a system.',
    'accepted-is-durable', 'retry-schedule', 'attempt-resigned', 'dead-letter-when', 'replay-new-cycle'),
  intro: positioning(`Every product that sends webhooks grows the same machinery around that request. ${product} is that machinery, `
    + 'run for you behind one API, so your team works on the product your customers pay for.',
  'accepted-is-durable', 'retry-schedule', 'attempt-resigned', 'replay-new-cycle'),
  columnBuild: ui('What you would build and run yourself'),
  columnProduct: ui(`What ${product} does`),
  rows: [
    { build: positioning('A durable queue or outbox in front of every send', 'accepted-is-durable'),
      product: fact('Commits each event and its intent to publish it before it answers 202.', 'accepted-is-durable') },
    { build: positioning('Fan-out to each customer endpoint', 'subscription-fanout'),
      product: fact('Delivers each event to every enabled endpoint subscribed to its exact type.', 'subscription-fanout') },
    { build: positioning('A retry scheduler with backoff, jitter and a deadline', 'retry-schedule'),
      product: fact('Retries on a published schedule: by default up to 8 attempts within 24 hours.', 'retry-schedule', 'retry-intervals') },
    { build: positioning('Request signing and signing-secret rotation', 'attempt-resigned'),
      product: fact('Signs every attempt afresh with the endpoint’s secret, and rotates a secret on request.', 'attempt-resigned', 'rotation-immediate') },
    { build: positioning('Guards against customer URLs that point inside your network', 'endpoint-url-rules'),
      product: fact('Accepts only public HTTPS endpoints and checks their DNS answers again at delivery time.', 'endpoint-url-rules', 'dns-rechecked') },
    { build: positioning('Attempt history, failure inspection and replay tooling', 'dead-letter-when'),
      product: fact('Keeps every delivery’s attempts, dead-letters what cannot succeed, and replays it as a new cycle when you ask.',
        'history-lifetime', 'dead-letter-when', 'replay-new-cycle') },
  ],
};

export const acceptance = {
  chapter: ui('Acceptance'),
  of: ui('of 5'),
  heading: positioning('Accepted means committed.', 'accepted-is-durable'),
  lead: claim('accepted-is-durable'),
  points: [
    fact('Retry without fear: the same Idempotency-Key returns the original event instead of creating a second one.', 'idempotency-window'),
    fact('No answer? Send the same request again with the same key.', 'sender-unknown-outcome'),
    fact('A request that is too large is refused whole, and nothing of it is stored.', 'request-body-limit'),
  ],
  more: ui('How acceptance works'),
  figureLabel: ui('Figure 2'),
  figureTitle: ui('Where the 202 comes from'),
  figureDescription: fact('Your app sends POST /v1/events. The API validates the request, writes the event and its intent to publish it '
    + 'in one PostgreSQL transaction and commits it. Only after the commit does it answer 202 Accepted. Deliveries to your endpoints come later.',
  'accepted-is-durable'),
  figure: {
    api: ui('API'),
    validate: ui('validate'),
    transaction: fact('PostgreSQL, one transaction', 'accepted-is-durable'),
    writeEvent: ui('write event'),
    writeIntent: ui('write publish intent'),
    commit: ui('commit'),
    accepted: ui('202 Accepted'),
    later: fact('Deliveries to your endpoints come after the commit.', 'accepted-is-durable'),
  },
  listingLabel: ui('Listing 1'),
  listingTitle: ui('Send an event'),
  requestTag: ui('Documentation sample'),
  responseTitle: ui('Response'),
  responseTag: ui('Illustrative values'),
};

export const retries = {
  chapter: ui('Retries'),
  of: ui('of 5'),
  heading: positioning('Retries follow a published schedule.', 'retry-intervals', 'retry-schedule'),
  lead: claim('retry-intervals'),
  figureLabel: ui('Figure 3'),
  figureTitle: ui('One delivery cycle, attempt by attempt'),
  figureDescription: fact('By default a cycle has up to 8 attempts. The retries come about 10 seconds, 1 minute, 5 minutes, 30 minutes, '
    + '2 hours, 5 hours and 10 hours after the attempt before them, each within plus or minus 50 % jitter, so the last attempt comes about '
    + '17.6 hours after the first, within the cycle’s 24-hour limit.', 'retry-intervals', 'retry-schedule'),
  figure: {
    attempt: ui('attempt'),
    first: ui('first attempt'),
    last: fact('last attempt ≈17.6 h', 'retry-intervals'),
    limit: fact('24 h cycle limit', 'retry-schedule'),
    jitter: fact('each wait varies by up to ±50 %', 'retry-intervals'),
    axis: ui('time since the first attempt, compressed'),
    waits: [fact('10 s', 'retry-intervals'), fact('1 min', 'retry-intervals'), fact('5 min', 'retry-intervals'), fact('30 min', 'retry-intervals'),
      fact('2 h', 'retry-intervals'), fact('5 h', 'retry-intervals'), fact('10 h', 'retry-intervals')],
  },
  retriedLabel: ui('What is retried'),
  retried: claim('retried-outcomes'),
  retryAfterLabel: ui('When your endpoint asks for time'),
  retryAfter: claim('retry-after'),
  timeoutsLabel: ui('How long each attempt may take'),
  timeouts: claim('attempt-timeouts'),
  more: ui('How retries work'),
};

export const failures = {
  chapter: ui('Failures'),
  of: ui('of 5'),
  heading: positioning('Failures stay where you can see them.', 'dead-letter-when', 'history-lifetime', 'replay-new-cycle'),
  lead: fact('A delivery whose cycle ends without success becomes a dead letter, with every attempt and its outcome kept.',
    'dead-letter-when', 'history-lifetime'),
  points: [
    fact('Fix the cause, then replay: the delivery gets a new cycle with a fresh attempt budget and the same webhook-id.', 'replay-new-cycle', 'same-webhook-id'),
    fact('Replay is a deliberate action, one dead-lettered delivery at a time, within 30 days of the event.', 'replay-conditions', 'replay-quota'),
    fact('History stays as long as the event: 30 days by default.', 'history-lifetime'),
  ],
  screenshotLabel: ui('Figure 4'),
  screenshotTitle: ui('Delivery detail: attempts, dead letter and replay'),
  screenshotPending: site('Screenshot pending. This frame will hold the delivery-detail screen of the dashboard, captured with synthetic data by the documentation screenshot pipeline.'),
  screenshotAlt: ui('Placeholder for a dashboard screenshot'),
  more: ui('How dead letters and replay work'),
  callouts: [
    ui('Each attempt, with its outcome and time'),
    ui('The dead letter and its reason'),
    ui('The replay, as a new cycle'),
  ],
};

export const duplicates = {
  chapter: ui('Duplicates'),
  of: ui('of 5'),
  heading: positioning('Duplicates are part of the contract.', 'at-least-once', 'duplicate-causes'),
  statement: claim('at-least-once'),
  sameId: claim('same-webhook-id'),
  causesLabel: ui('Why a delivery can arrive again'),
  causes: claim('duplicate-causes'),
  keepLabel: ui('What your receiver keeps'),
  keep: claim('deduplicate-24-hours'),
  listingLabel: ui('Listing 2'),
  listingTitle: ui('A receiver that skips repeated webhook-id values'),
  listingTag: ui('Documentation sample, excerpt'),
};

export const signing = {
  chapter: ui('Signatures'),
  of: ui('of 5'),
  // The maintainer's heading "Signed with HMAC-SHA256. Verify with published test vectors." waits for a
  // signing-scheme claim in the register (design feedback section 1); this supported formulation is used until then.
  heading: positioning('Signed on every attempt. Verify with published test vectors.', 'attempt-resigned', 'secret-format'),
  lead: claim('attempt-resigned'),
  points: [
    claim('timestamp-tolerance'),
    claim('secret-shown-once'),
  ],
  listingLabel: ui('Listing 3'),
  listingTitle: ui('Verify a signature'),
  listingTag: ui('Documentation samples'),
  tabs: { node: ui('Node.js'), python: ui('Python'), go: ui('Go'), java: ui('Java') },
  vectorTitle: ui('Test vector A, from the receiver contract'),
  vectorFields: {
    secret: ui('secret'),
    id: ui('webhook-id'),
    timestamp: ui('webhook-timestamp'),
    body: ui('body'),
    signature: ui('expected webhook-signature'),
  },
  vectorNote: ui('Test keys only.'),
  lab: ui('Open the signature lab'),
};

export const playgroundEntry = {
  heading: positioning('See every outcome before you integrate.', 'retried-outcomes', 'dead-letter-when', 'replay-new-cycle'),
  body: site('The playground walks through the scenarios your receiver has to handle: a clean delivery, mixed outcomes, a receiver that keeps failing, duplicates and replay. It uses the published retry policy and signature test vectors, and nothing leaves your browser.'),
  scenarios: [ui('Successful delivery'), ui('Mixed endpoint outcomes'), ui('A receiver that keeps failing'), ui('The same request sent twice'),
    ui('Replay of a dead letter')],
};

export const security = {
  heading: positioning('Security, described plainly.', 'tenant-isolation', 'api-key-hash-only', 'endpoint-url-rules'),
  items: [
    { label: ui('Scoped by key'), text: fact('Every request reads or changes only the resources of its API key’s project.', 'tenant-isolation') },
    { label: ui('Keys stored as hashes'), text: fact('An API key is shown once; only its SHA-256 hash is stored.', 'api-key-hash-only') },
    { label: ui('Public HTTPS endpoints only'), text: fact('Endpoint URLs must be HTTPS on port 443 and resolve to public addresses, checked again at delivery time.',
      'endpoint-url-rules', 'dns-rechecked') },
    { label: ui('Your responses stay yours'), text: fact(`${product} stores none of your endpoint’s response body.`, 'response-body-not-stored') },
  ],
  more: ui('Read the security page'),
};

export const beta = {
  access: programme('access-line'),
  partners: programme('partners-offer'),
  body: positioning(`Join the waitlist to hear from us, and tell us if you would like to shape ${product} as a design partner.`, 'accepted-is-durable'),
  partnersLink: ui('About design partners'),
  waitlistLink: programme('cta-waitlist'),
};

export const faq = {
  heading: ui('Questions'),
  items: [
    { q: ui('Is it generally available?'), a: programme('access-line') },
    { q: ui('Can a delivery arrive more than once?'), a: claim('at-least-once') },
    { q: ui('Are deliveries ordered?'), a: claim('no-ordering') },
    { q: ui('How long does it keep retrying?'), a: claim('retry-schedule') },
  ],
  more: ui('All questions'),
};

export const closing = {
  heading: positioning('Spend your roadmap on your product.', 'accepted-is-durable', 'retry-schedule', 'replay-new-cycle'),
  body: positioning('Leave durable acceptance, signing, retries and replay to an API built for them.',
    'accepted-is-durable', 'attempt-resigned', 'retry-schedule', 'replay-new-cycle'),
  access: programme('access-line'),
  noAccess: programme('no-access'),
};
