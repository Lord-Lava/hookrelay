// The forbidden list of plan A.3.2 (the docs list plus the marketing extras), shared by the page
// gate (scripts/check-forbidden.ts), the stylesheet and script gate (scripts/check-assets.ts), the
// metadata gate and the registry test. Every rule has an id: ledger.json maps each FORBIDDEN and
// QUALIFIED row of the claims ledger to the rules, claims or programme statements that enforce it
// (MW-D03, test/ledger.test.ts). A sentence that a rule matches passes only as a verbatim claim or as
// a registered sentence of allowed-phrases.json (MW-D02).
export interface ForbiddenRule {
  id: string;
  pattern: RegExp;
  why: string;
}

export const FORBIDDEN: readonly ForbiddenRule[] = [
  { id: 'exactly-once', pattern: /exactly[- ]once/i, why: 'delivery promise' },
  { id: 'guarantee', pattern: /\bguarantee[ds]?\b/i, why: 'delivery promise' },
  { id: 'never-lose', pattern: /never (?:lose|miss|drop)|no data loss|lossless/i, why: 'delivery promise' },
  { id: 'hundred-percent', pattern: /100\s?%|99(?:\.\d+)?\s?%/, why: 'availability or delivery figure' },
  { id: 'ordering', pattern: /\bin[- ]order\b|ordered delivery|delivered in order/i, why: 'ordering' },
  { id: 'real-time', pattern: /real[- ]time|\binstant(?:ly)?\b/i, why: 'delivery promise' },
  { id: 'exponential', pattern: /exponential/i, why: 'retry wording' },
  // Retry-After behaviour only through the retry-after claim; per-endpoint or per-customer policies.
  { id: 'retry-after-outside-claim', pattern: /Retry-After/, why: 'retry wording' },
  { id: 'per-endpoint-retry-policy', pattern: /(?:per|each)[- ](?:endpoint|customer)[- ]retr(?:y|ies)|custom retry polic/i, why: 'retry wording' },
  { id: 'availability', pattern: /\bSLA\b|service[- ]level agreement|\buptime\b|24\/7|always[- ]on/i, why: 'availability' },
  { id: 'topology', pattern: /high[- ]availability|\bredundan|fault[- ]tolerant|multi[- ]region|\bglobal(?:ly)?\b|edge network/i, why: 'topology and region' },
  { id: 'maturity', pattern: /production[- ]ready|\bGA\b|now live|enterprise[- ](?:grade|ready)|battle[- ]tested|launching soon/i, why: 'maturity' },
  { id: 'access', pattern: /sign[- ]?up|self[- ]serv|start in minutes|available now/i, why: 'access' },
  { id: 'security-absolute', pattern: /fully secure|\bsecure\b|SSRF[- ]proof|zero vulnerabilities|vulnerability[- ]free|bank[- ]grade|verifiable anywhere/i, why: 'security absolute' },
  { id: 'security-feature-absent', pattern: /\bKMS\b|\bHSM\b|envelope encryption|\bmTLS\b|end[- ]to[- ]end encrypt|\bWAF\b|DDoS|per[- ]IP rate|zero[- ]downtime|dual signatures/i, why: 'security feature that does not exist' },
  { id: 'destinations', pattern: /any URL|any port|plain HTTP\b|\bVPC\b|private[- ]network destination/i, why: 'destinations' },
  { id: 'backups', pattern: /point[- ]in[- ]time recovery|\bRPO\b|\bRTO\b|cross[- ]region backup/i, why: 'backups' },
  { id: 'distribution', pattern: /open[- ]source|\bOSS\b|\bMIT\b|community edition|self[- ]host|on[- ]prem/i, why: 'distribution and licence' },
  { id: 'source-visible', pattern: /source[- ](?:visible|available)|view the source|read the source/i, why: 'distribution and licence' },
  { id: 'developer-surface', pattern: /\bSDKs?\b|client librar|npm install|white[- ]label|five[- ]minute|drop[- ]in/i, why: 'developer surface' },
  // The signing scheme and Standard Webhooks only through the signing-scheme claim (not yet published).
  { id: 'signing-scheme-outside-claim', pattern: /HMAC[- ]?SHA-?256|Standard Webhooks|\bv1a\b/i, why: 'developer surface' },
  { id: 'identity', pattern: /\bSSO\b|\bSAML\b|\bSCIM\b|social login|two[- ]factor|\b2FA\b/i, why: 'identity' },
  { id: 'feature-absent', pattern: /batch replay|bulk replay|replay any|auto[- ]disable|circuit[- ]break|event search|dark mode|replayable failures/i, why: 'feature that does not exist' },
  { id: 'feature-absent-console', pattern: /endpoint health|health score|wildcard subscription|inspect (?:the )?response|response (?:body|header) inspection|delivery metrics|\bcharts?\b|failure alerts?|usage page|billing page|key rotation|key scopes?|key expiry|invite by email|email notifications?/i, why: 'feature that does not exist' },
  // Broker outages only through the proposed broker-outage claim; never a recovery time.
  { id: 'broker-outage', pattern: /broker (?:outage|is down|returns|recover)|when the broker/i, why: 'reliability statement without a claim' },
  // Visible failures are kept for as long as their event, never "forever".
  { id: 'forever', pattern: /\bforever\b|indefinitely|permanently stored/i, why: 'retention promise' },
  // Tenant isolation in application-level wording only (tenant-isolation claim), never "isolated".
  { id: 'isolated', pattern: /\bisolated\b|isolated (?:infrastructure|environments?)|dedicated (?:infrastructure|instance)/i, why: 'topology and region' },
  // The audit log is a console feature statement that needs its ledger row's wording.
  { id: 'audit-log', pattern: /\baudit (?:log|trail)\b/i, why: 'feature statement without its ledger wording' },
  // QUALIFIED rows without a published claim yet: their wording is refused until a claim or a
  // registered sentence carries it (B16, B17, B20, B21, D1, E11, E14, E18).
  { id: 'host-firewall', pattern: /host firewall|egress (?:firewall|filter)|outbound traffic (?:is )?restricted/i, why: 'infrastructure statement without a claim' },
  // B17's wording only; B4 (signing secrets encrypted at rest) is a SAFE row.
  { id: 'credential-storage', pattern: /never (?:stored|kept) unencrypted|credentials? (?:are |is )?(?:never stored unencrypted|encrypted)/i, why: 'security statement without a claim' },
  { id: 'internal-endpoints', pattern: /(?:metrics|health) endpoints?|not exposed to the internet/i, why: 'infrastructure statement without a claim' },
  { id: 'backup-wording', pattern: /\bbackups?\b|tested restores?|restore drills?|continuously archived/i, why: 'backups' },
  { id: 'docs-live', pattern: /\bdocs\.[a-z0-9-]+\.[a-z]{2,}\b|documentation (?:site )?is (?:live|available)/i, why: 'developer surface' },
  { id: 'account-deletion', pattern: /delete your (?:account|organi[sz]ation)|account deletion/i, why: 'retention statement without a claim' },
  { id: 'noisy-neighbour', pattern: /slow endpoint|noisy neighbou?rs?|other tenants?/i, why: 'reliability statement without a claim' },
  { id: 'licensing-on-request', pattern: /commercial licen[cs]|licen[cs]ing on request|on-prem(?:ises)? licen/i, why: 'distribution and licence' },
  { id: 'commercial-price', pattern: /[$€£₹]\s?\d|per month|\/mo\b|free tier|\btrial\b|trusted by|testimonial/i, why: 'commercial proof or price' },
  // MW-Q28's limits on "free during the private beta": no unlimited use, no lifetime, for-life or
  // grandfathered offer, and no card, payment or billing details.
  { id: 'commercial-free-terms', pattern: /\bunlimited\b|\blifetime (?:access|deal|plan|pricing|free)|free for life|grandfather|credit card|payment (?:details|card|information|method)|billing (?:details|information|address)/i, why: 'commercial proof or price' },
  { id: 'commercial-proof', pattern: /\btiers?\b|\bplans? (?:start|from)|\blogos?\b|counter of|events delivered so far/i, why: 'commercial proof or price' },
  { id: 'compliance', pattern: /SOC\s?2|ISO\s?27001|HIPAA|\bPCI\b|GDPR|\bDPDP\b|\bRBI\b|data residency|never leaves India|WCAG (?:compliant|conformant)|fully accessible/i, why: 'compliance' },
  // Any percentage except the published jitter (±50 %), which comes from the retry-intervals claim.
  { id: 'percentage', pattern: /(?<!±)\b\d{1,3}(?:\.\d+)?\s?%/, why: 'percentage figure' },
  { id: 'performance', pattern: /\blatency\b|throughput|\bbenchmark|per second|\/s\b|\b\d+\s?ms\b|millions? of|billions? of|events? (?:a|per) (?:day|month)/i, why: 'performance' },
  { id: 'hosting', pattern: /\bAzure\b|\bAWS\b|Amazon Web Services|\bGCP\b|Google Cloud|Hetzner|DigitalOcean|Central India|South India|Mumbai|Pune|Chennai|eastus|westeurope|availability zone|\bregion\b/i, why: 'hosting provider or region' },
  { id: 'fork-contribute', pattern: /\bfork\b|\bcontribut/i, why: 'distribution and licence' },
  { id: 'developer-surface-docs', pattern: /complete API reference|quick ?start|vendor[- ]compatible|compatible with Svix/i, why: 'developer surface' },
];

/** Forbidden matches in one piece of text. */
export function forbiddenIn(text: string): { id: string; match: string; why: string }[] {
  return FORBIDDEN.flatMap((rule) => {
    const match = rule.pattern.exec(text);
    return match ? [{ id: rule.id, match: match[0], why: rule.why }] : [];
  });
}
