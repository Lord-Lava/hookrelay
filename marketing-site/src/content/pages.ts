// Copy of the content pages: /how-it-works, /security, /early-access, /design-partners, /faq,
// /playground, /privacy, /terms and the 404 page. Reliability statements are claims rendered
// verbatim; see src/content/copy.ts for the kinds.
import { brand } from '../config/site.ts';
import { claim, fact, positioning, programme, site, ui } from './copy.ts';

const product = brand.productName;

export interface Chapter {
  id: string;
  title: ReturnType<typeof ui>;
  intro: ReturnType<typeof fact>;
  claims: ReturnType<typeof claim>[];
}

export const howItWorks = {
  meta: fact(`How ${product} accepts, signs, delivers, retries and replays webhooks: the delivery contract, sentence by sentence.`,
    'accepted-is-durable', 'attempt-resigned', 'retry-schedule', 'replay-new-cycle'),
  title: ui('How it works'),
  heading: positioning('The delivery contract, in full.', 'accepted-is-durable', 'retry-schedule', 'at-least-once'),
  lead: site(`Every sentence below is the published wording of the ${product} delivery contract, taken from the claims register of the released documentation.`),
  contents: ui('On this page'),
  chapters: [
    { id: 'acceptance', title: ui('Acceptance'),
      intro: fact('An event is accepted only when it is stored, and a request can be repeated safely.', 'accepted-is-durable', 'idempotency-window'),
      claims: [claim('accepted-is-durable'), claim('idempotency-window'), claim('sender-unknown-outcome'), claim('sender-503-not-stored'),
        claim('request-body-limit'), claim('event-type-format'), claim('limits-configurable')] },
    { id: 'fan-out', title: ui('Fan-out'),
      intro: fact('Each event is delivered to the endpoints subscribed to its type.', 'subscription-fanout'),
      claims: [claim('subscription-fanout'), claim('subscription-limit'), claim('endpoint-limits'), claim('disabled-skips-new-events'), claim('url-change-retargets')] },
    { id: 'signatures', title: ui('Signatures'),
      intro: fact('Every attempt is signed, and receivers verify it with the endpoint’s secret.', 'attempt-resigned'),
      claims: [claim('attempt-resigned'), claim('secret-format'), claim('one-v1-item'), claim('timestamp-tolerance'), claim('secret-shown-once'),
        claim('rotation-immediate'), claim('rotation-overlap')] },
    { id: 'retries', title: ui('Attempts and retries'),
      intro: fact('Failed attempts are retried on a published schedule within a deadline.', 'retry-schedule', 'retry-intervals'),
      claims: [claim('retry-schedule'), claim('retry-intervals'), claim('attempt-timeouts'), claim('retried-outcomes'), claim('only-2xx-delivered'),
        claim('retry-after'), claim('response-body-not-stored')] },
    { id: 'replay', title: ui('Dead letters and replay'),
      intro: fact('What cannot be delivered is kept, and can be replayed by hand.', 'dead-letter-when', 'replay-new-cycle'),
      claims: [claim('dead-letter-when'), claim('replay-conditions'), claim('replay-new-cycle'), claim('cycles'), claim('replay-idempotent'),
        claim('replay-quota'), claim('history-lifetime'), claim('disable-keeps-deadline'), claim('delete-cancels')] },
    { id: 'duplicates', title: ui('Duplicates and order'),
      intro: fact('Receivers deduplicate by webhook-id and do not rely on order.', 'same-webhook-id', 'no-ordering'),
      claims: [claim('at-least-once'), claim('same-webhook-id'), claim('duplicate-causes'), claim('deduplicate-24-hours'), claim('no-ordering')] },
    { id: 'endpoint-rules', title: ui('Endpoint URL rules'),
      intro: fact('Endpoints must be public HTTPS addresses, checked when they are saved and again when a delivery is sent.', 'endpoint-url-rules', 'dns-rechecked'),
      claims: [claim('endpoint-url-rules'), claim('dns-rechecked'), claim('ssrf-at-delivery'), claim('tls-requirements')] },
  ] as Chapter[],
  promisesTitle: ui('What it does not promise'),
  promises: [claim('at-least-once'), claim('no-ordering'), claim('only-2xx-delivered')],
  figureNote: ui('Figure 3, repeated from the homepage'),
};

export const securityPage = {
  meta: fact(`How ${product} scopes requests, stores keys and secrets and protects outbound delivery.`,
    'tenant-isolation', 'api-key-hash-only', 'endpoint-url-rules'),
  title: ui('Security'),
  heading: positioning('Security, described plainly.', 'tenant-isolation', 'api-key-hash-only', 'endpoint-url-rules'),
  lead: site('This page describes the controls in the released product in plain words. Each statement is the published wording of the delivery contract.'),
  sections: [
    { id: 'isolation', title: ui('Tenant isolation'), claims: [claim('tenant-isolation')] },
    { id: 'api-keys', title: ui('API keys'), claims: [claim('api-key-hash-only'), claim('api-key-revocation')] },
    { id: 'signing-secrets', title: ui('Signing secrets'), claims: [claim('secret-format'), claim('secret-shown-once'), claim('rotation-immediate'), claim('rotation-overlap')] },
    { id: 'outbound', title: ui('Outbound delivery'), claims: [claim('endpoint-url-rules'), claim('dns-rechecked'), claim('ssrf-at-delivery'),
      claim('tls-requirements'), claim('attempt-timeouts'), claim('response-body-not-stored')] },
    { id: 'limits', title: ui('Limits and quotas'), claims: [claim('request-body-limit'), claim('project-request-quota'), claim('replay-quota'), claim('edge-limits')] },
  ],
  reportTitle: ui('Reporting a vulnerability'),
  report: site('The vulnerability-reporting route is not published on this site yet.'),
};

export const earlyAccess = {
  meta: site(`The ${product} waitlist. This preview collects no data.`),
  access: programme('access-line'),
  noAccess: programme('no-access'),
  heading: programme('cta-waitlist'),
  previewTitle: ui('This is a preview'),
  preview: site('This preview collects no data. The form below is disabled, and nothing you type is sent anywhere.'),
  form: {
    title: ui('Waitlist form'),
    email: ui('Work email'),
    emailHint: ui('Use the address you would like us to contact.'),
    partner: ui('I would like to talk about becoming a design partner'),
    disabled: site('The form is disabled in this preview.'),
  },
  meanwhileTitle: ui('Explore while you wait'),
  meanwhile: [
    { label: ui('The delivery contract, in full'), href: 'howItWorks' as const },
    { label: ui('The playground'), href: 'playground' as const },
    { label: ui('Security, described plainly'), href: 'security' as const },
    { label: ui('About design partners'), href: 'designPartners' as const },
  ],
};

export const designPartners = {
  meta: site(`The ${product} design-partner terms.`),
  title: ui('Design partners'),
  heading: ui('Design partners'),
  offerTitle: ui('What you get'),
  offer: programme('partners-offer'),
  askTitle: ui('What we ask'),
  ask: [programme('partners-ask-contact'), programme('partners-ask-time'), programme('partners-ask-traffic')],
  termTitle: ui('The agreement'),
  term: programme('partners-agreement'),
  howTitle: ui('How to apply'),
  how: site('Choose the design-partner option in the waitlist form.'),
  access: programme('access-line'),
  noAccess: programme('no-access'),
};

export const faqPage = {
  meta: fact(`Answers about ${product}: delivery semantics, retries, signatures and replay.`, 'at-least-once', 'retry-schedule'),
  title: ui('FAQ'),
  heading: ui('Questions and answers'),
  groups: [
    { title: ui('The waitlist'), items: [
      { q: ui('Is it generally available?'), a: programme('access-line') },
      { q: ui('Does joining the waitlist give me an account?'), a: programme('no-access') },
    ] },
    { title: ui('Delivery'), items: [
      { q: ui('What does a 202 mean?'), a: claim('accepted-is-durable') },
      { q: ui('Can a delivery arrive more than once?'), a: claim('at-least-once') },
      { q: ui('Are deliveries ordered?'), a: claim('no-ordering') },
      { q: ui('Which events does an endpoint receive?'), a: claim('subscription-fanout') },
      { q: ui('What counts as delivered?'), a: claim('only-2xx-delivered') },
    ] },
    { title: ui('Retries and replay'), items: [
      { q: ui('How long does it keep retrying?'), a: claim('retry-schedule') },
      { q: ui('How far apart are the retries?'), a: claim('retry-intervals') },
      { q: ui('Which failures are retried?'), a: claim('retried-outcomes') },
      { q: ui('Which deliveries can be replayed?'), a: claim('replay-conditions') },
      { q: ui('What does a replay do?'), a: claim('replay-new-cycle') },
    ] },
    { title: ui('Signatures and receivers'), items: [
      { q: ui('How do I verify a request?'), a: claim('attempt-resigned') },
      { q: ui('How long should I keep processed webhook-id values?'), a: claim('deduplicate-24-hours') },
      { q: ui('How old may a request’s timestamp be?'), a: claim('timestamp-tolerance') },
    ] },
  ],
};

export const playgroundPage = {
  meta: site(`The ${product} playground: delivery scenarios, the published retry policy and signature test vectors.`),
  title: ui('Playground'),
  heading: positioning('See every outcome before you integrate.', 'retried-outcomes', 'dead-letter-when', 'replay-new-cycle'),
  lead: site('The playground shows what your receiver has to handle, using the published retry policy and the receiver contract’s test vectors. Nothing on this page sends a request.'),
  status: site('The interactive simulator and the in-browser signature check are not built yet. This page describes each scenario and shows the published values they will use.'),
  scenariosTitle: ui('Delivery scenarios'),
  scenarios: [
    { title: ui('Successful delivery'), text: fact('One attempt gets a 2xx response, and the delivery is delivered.', 'only-2xx-delivered') },
    { title: ui('Mixed endpoint outcomes'), text: fact('One event reaches three endpoints: one succeeds at once, one is retried and succeeds, one fails permanently and is dead-lettered.',
      'subscription-fanout', 'retried-outcomes', 'dead-letter-when') },
    { title: ui('A receiver that keeps failing'), text: fact('By default up to 8 attempts within 24 hours; when the cycle ends without success, the delivery is dead-lettered.',
      'retry-schedule', 'dead-letter-when') },
    { title: ui('The same request sent twice'), text: claim('idempotency-window') },
    { title: ui('Replay of a dead letter'), text: claim('replay-new-cycle') },
  ],
  policyTitle: ui('The published retry policy'),
  labTitle: ui('Signature lab'),
  labLead: claim('attempt-resigned'),
  vectorsTitle: ui('Known-answer vectors from the receiver contract'),
  vectorA: ui('Vector A'),
  vectorB: ui('Vector B'),
  opensslTitle: ui('Reproduce vector A with OpenSSL'),
  opensslTag: ui('From the receiver contract'),
};

export const legal = {
  privacy: {
    meta: site('The privacy notice is not published yet.'),
    title: ui('Privacy'),
    heading: ui('Privacy notice'),
    status: site('The privacy notice is not published yet.'),
    preview: site('This preview collects no personal data: it sets no cookie, runs no analytics and sends nothing to another server. It keeps your theme choice in your browser’s local storage.'),
  },
  terms: {
    meta: site('The terms of use are not published yet.'),
    title: ui('Terms'),
    heading: ui('Terms of use'),
    status: site('The terms of use are not published yet.'),
  },
};

export const notFound = {
  meta: ui('Page not found'),
  title: ui('Page not found'),
  heading: ui('This page does not exist.'),
  lead: ui('Try one of these instead.'),
  home: ui('Home'),
};
