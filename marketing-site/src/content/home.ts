// The homepage copy (plan 6.3; maintainer direction and design feedback of 2026-12-15). Each entry
// names the published claims it rests on; see src/content/copy.ts for the kinds.
import { screenshots } from '../config/screenshots.ts';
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
      'Endpoint A succeeds on the first attempt. Endpoint B fails twice, is retried by default and succeeds on the third attempt. ' +
      'Endpoint C fails permanently and is dead-lettered in cycle 0. You replay it with a request, which starts cycle 1, and in this example cycle 1 succeeds.',
    'accepted-is-durable', 'subscription-fanout', 'attempt-resigned', 'retried-outcomes', 'retry-intervals', 'dead-letter-when',
    'replay-new-cycle', 'cycles'),
  caption: fact('Illustrative simulation of documented behaviour, not a product screen. Endpoints may receive their deliveries in any order, '
    + 'and a 202 does not mean any endpoint has been called.', 'no-ordering', 'accepted-is-durable'),
  steps: [
    fact('Your app sends one event, with an idempotency key.', 'idempotency-window'),
    fact(`${product} writes the event and its intent to publish it to PostgreSQL and commits both in one transaction.`, 'accepted-is-durable'),
    fact('Only then does it answer 202 Accepted: stored, not yet delivered.', 'accepted-is-durable'),
    fact('Later, fan-out creates one delivery for each enabled endpoint subscribed to the event type, and every attempt is signed afresh.',
      'subscription-fanout', 'attempt-resigned'),
    fact('Endpoint A answers 200: delivered. Endpoint B answers 503 and then times out: by default both are retried, about 10 seconds and then about 1 minute later, '
      + 'and the third attempt, with the same webhook-id, gets 200. Endpoint C answers 410, a failure that sending again cannot fix, so its delivery is dead-lettered at once in cycle 0.',
    'only-2xx-delivered', 'retried-outcomes', 'retry-intervals', 'same-webhook-id', 'dead-letter-when'),
    fact('You start a replay of C’s dead-lettered delivery with a request. It opens cycle 1 with the same webhook-id, '
      + 'and cycle 0 and its attempts are kept. In this example cycle 1 gets 200; a replay can fail again.',
    'replay-new-cycle', 'replay-conditions', 'same-webhook-id', 'cycles'),
  ],
  transcriptToggle: ui('Show the steps as text'),
  compression: fact('The animation compresses time: real retries wait about 10 s, 1 min, 5 min and longer.', 'retry-intervals'),
  player: {
    group: ui('Playback of Figure 1'),
    pause: ui('Pause'),
    play: ui('Play'),
    previous: ui('Previous step'),
    next: ui('Next step'),
    restart: ui('Play from the start'),
    // Short names of the six steps on the progress track (the transcript has the full sentences).
    steps: [ui('Send'), ui('Commit'), ui('202'), ui('Fan-out'), ui('Attempts'), ui('Replay')],
  },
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
    // The store is named by the evidence of accepted-is-durable: docs/openapi.yaml at the contract
    // tag, /v1/events 202 response, "Event committed to PostgreSQL and transactional outbox."
    // (review finding R27; the 263 KB file is cited, not copied into contract/).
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
    manualReplay: fact('Manual replay', 'replay-new-cycle'),
    deadCycle0: fact('Dead-lettered, cycle 0', 'dead-letter-when', 'cycles'),
    replayCycle1: fact('you replay: cycle 1', 'replay-new-cycle', 'cycles'),
    cycle1Delivered: fact('Delivered, cycle 1', 'replay-new-cycle', 'cycles'),
    code200: ui('200'),
    code503: ui('503'),
    timeout: ui('timeout'),
    code410: ui('410'),
    wait10s: fact('≈10 s', 'retry-intervals'),
    wait1min: fact('≈1 min', 'retry-intervals'),
    sameId: fact('same webhook-id', 'same-webhook-id'),
    final: fact('final', 'replay-new-cycle'),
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
      product: fact('Delivers each event to every enabled endpoint subscribed to its exact type when it is fanned out, up to 1000 endpoints per project.', 'subscription-fanout', 'endpoint-limits') },
    { build: positioning('A retry scheduler with backoff, jitter and a deadline', 'retry-schedule'),
      product: fact('Retries on a published schedule: by default up to 8 attempts within 24 hours.', 'retry-schedule', 'retry-intervals') },
    { build: positioning('Request signing and signing-secret rotation', 'attempt-resigned'),
      product: fact('Signs every attempt afresh with the endpoint’s secret, and rotates a secret on request.', 'attempt-resigned', 'rotation-immediate') },
    { build: positioning('Guards against customer URLs that point inside your network', 'endpoint-url-rules'),
      product: fact('Accepts only public HTTPS endpoints and checks their DNS answers again at delivery time.', 'endpoint-url-rules', 'dns-rechecked') },
    { build: positioning('Attempt history, failure inspection and replay tooling', 'dead-letter-when'),
      product: fact('Keeps each delivery’s attempts for as long as its event, dead-letters what cannot succeed, and replays a dead-lettered delivery as a new cycle when you ask, within 30 days of the event.',
        'history-lifetime', 'dead-letter-when', 'replay-new-cycle', 'replay-conditions') },
  ],
};

export const acceptance = {
  chapter: ui('Acceptance'),
  of: ui('of 5'),
  heading: positioning('Accepted means committed.', 'accepted-is-durable'),
  lead: claim('accepted-is-durable'),
  points: [
    fact('Retry without fear: for at least 30 days, the same Idempotency-Key with the same content returns the original event instead of creating a second one.', 'idempotency-window'),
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
    + '2 hours, 5 hours and 10 hours after the attempt before them, each within ±50 % jitter, so the last attempt comes about '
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
    fact('Replay is a request you make, for one dead-lettered delivery at a time, while its endpoint is enabled and within 30 days of the event.', 'replay-conditions', 'replay-quota'),
    fact('History stays as long as the event: 30 days by default.', 'history-lifetime'),
  ],
  more: ui('How dead letters and replay work'),
  figureLabel: ui('Figure 4'),
  figureTitle: ui('One delivery’s record: a dead letter and its replay'),
  figureTag: ui('Illustrative'),
  record: {
    caption: fact('Every cycle and attempt of a delivery is kept with its outcome for as long as its event; attempt numbers continue across cycles, and every attempt carries the same webhook-id.',
      'cycles', 'history-lifetime', 'same-webhook-id'),
    tableLabel: ui('The record as a table'),
    columns: { cycle: ui('Cycle'), attempt: ui('Attempt'), response: ui('Response'), outcome: ui('Outcome') },
    rows: [
      { cycle: ui('0'), attempt: ui('1'), response: ui('410 Gone'), outcome: fact('Failed permanently: dead-lettered', 'dead-letter-when') },
      { cycle: ui('1'), attempt: ui('2'), response: ui('200 OK'), outcome: fact('Delivered, after your replay', 'replay-new-cycle') },
    ],
    note: fact('A replay opens the next cycle with a fresh attempt budget; the dead-lettered cycle stays in the history.', 'replay-new-cycle', 'cycles'),
    /** Shown until the captures are. */
    pending: screenshots.enabled ? null : site('Dashboard screenshots of this record are added when the dashboard capture pipeline produces them.'),
  },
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
  lab: ui('See the known-answer vectors'),
};

export const playgroundEntry = {
  heading: positioning('See the outcomes your receiver has to handle.', 'retried-outcomes', 'dead-letter-when', 'replay-new-cycle'),
  body: site('The playground describes the delivery scenarios a receiver meets, with the published retry policy and the receiver contract’s known-answer vectors. The interactive scenarios arrive in a later preview.'),
  scenarios: [ui('Successful delivery'), ui('Mixed endpoint outcomes'), ui('A receiver that keeps failing'), ui('The same request sent twice'),
    ui('Replay of a dead letter')],
};

export const security = {
  heading: positioning('Security, described plainly.', 'tenant-isolation', 'api-key-hash-only', 'endpoint-url-rules'),
  items: [
    { label: fact('Scoped by key', 'tenant-isolation'), text: fact('Every request reads or changes only the resources of its API key’s project.', 'tenant-isolation') },
    { label: fact('Keys stored as hashes', 'api-key-hash-only'), text: fact('An API key is shown once; only its SHA-256 hash is stored.', 'api-key-hash-only') },
    { label: fact('Public HTTPS endpoints only', 'endpoint-url-rules'), text: fact('Endpoint URLs must be HTTPS on port 443 and resolve to public addresses, checked again at delivery time.',
      'endpoint-url-rules', 'dns-rechecked') },
    { label: fact('Response bodies are not stored', 'response-body-not-stored'), text: fact(`${product} stores none of your endpoint’s response body.`, 'response-body-not-stored') },
  ],
  more: ui('Read the security page'),
};

export const beta = {
  access: programme('access-line'),
  partners: programme('partners-offer'),
  partnersLink: ui('About design partners'),
  waitlistLink: programme('cta-waitlist'),
};

export const faq = {
  heading: ui('Questions'),
  items: [
    { q: ui('Can I use it today?'), a: programme('access-line') },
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
