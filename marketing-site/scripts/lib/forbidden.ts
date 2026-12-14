// The forbidden list of plan A.3.2 (the docs list plus the marketing extras), shared by the page
// gate (scripts/check-forbidden.ts) and the stylesheet and script gate (scripts/check-assets.ts).
export const FORBIDDEN: readonly { pattern: RegExp; why: string }[] = [
  { pattern: /exactly[- ]once/i, why: 'delivery promise' },
  { pattern: /\bguarantee[ds]?\b/i, why: 'delivery promise' },
  { pattern: /never (?:lose|miss|drop)|no data loss|lossless/i, why: 'delivery promise' },
  { pattern: /100\s?%|99(?:\.\d+)?\s?%/, why: 'availability or delivery figure' },
  { pattern: /\bin[- ]order\b|ordered delivery|delivered in order/i, why: 'ordering' },
  { pattern: /real[- ]time|\binstant(?:ly)?\b/i, why: 'delivery promise' },
  { pattern: /exponential/i, why: 'retry wording' },
  { pattern: /\bSLA\b|service[- ]level agreement|\buptime\b|24\/7|always[- ]on/i, why: 'availability' },
  { pattern: /high[- ]availability|\bredundan|fault[- ]tolerant|multi[- ]region|\bglobal(?:ly)?\b|edge network/i, why: 'topology and region' },
  { pattern: /production[- ]ready|\bGA\b|now live|enterprise[- ](?:grade|ready)|battle[- ]tested|launching soon/i, why: 'maturity' },
  { pattern: /sign[- ]?up|self[- ]serv|start in minutes|available now/i, why: 'access' },
  { pattern: /fully secure|\bsecure\b|SSRF[- ]proof|zero vulnerabilities|vulnerability[- ]free|bank[- ]grade/i, why: 'security absolute' },
  { pattern: /\bKMS\b|\bHSM\b|envelope encryption|\bmTLS\b|end[- ]to[- ]end encrypt|\bWAF\b|DDoS|per[- ]IP rate|zero[- ]downtime|dual signatures/i, why: 'security feature that does not exist' },
  { pattern: /any URL|any port|plain HTTP\b|\bVPC\b|private[- ]network destination/i, why: 'destinations' },
  { pattern: /point[- ]in[- ]time recovery|\bRPO\b|\bRTO\b|cross[- ]region backup/i, why: 'backups' },
  { pattern: /open[- ]source|\bOSS\b|\bMIT\b|community edition|self[- ]host|on[- ]prem/i, why: 'distribution and licence' },
  { pattern: /\bSDKs?\b|client librar|npm install|white[- ]label|five[- ]minute|drop[- ]in/i, why: 'developer surface' },
  { pattern: /\bSSO\b|\bSAML\b|\bSCIM\b|social login|two[- ]factor|\b2FA\b/i, why: 'identity' },
  { pattern: /batch replay|bulk replay|replay any|auto[- ]disable|circuit[- ]break|event search|dark mode/i, why: 'feature that does not exist' },
  { pattern: /[$€£₹]\s?\d|per month|\/mo\b|free tier|\btrial\b|trusted by|testimonial/i, why: 'commercial proof or price' },
  { pattern: /SOC\s?2|ISO\s?27001|HIPAA|\bPCI\b|GDPR|\bDPDP\b|\bRBI\b|data residency|WCAG (?:compliant|conformant)|fully accessible/i, why: 'compliance' },
  // Any percentage except the published jitter (±50 %), which comes from the retry-intervals claim.
  { pattern: /(?<!±)\b\d{1,3}(?:\.\d+)?\s?%/, why: 'percentage figure' },
  { pattern: /\blatency\b|throughput|\bbenchmark|per second|\/s\b|\b\d+\s?ms\b|millions? of|billions? of|events? (?:a|per) (?:day|month)/i, why: 'performance' },
  { pattern: /\bAzure\b|\bAWS\b|Amazon Web Services|\bGCP\b|Google Cloud|Hetzner|DigitalOcean|Central India|South India|Mumbai|Pune|Chennai|eastus|westeurope|availability zone|\bregion\b/i, why: 'hosting provider or region' },
  { pattern: /\bfork\b|\bcontribut/i, why: 'distribution and licence' },
  { pattern: /endpoint health|health score|wildcard subscription|inspect (?:the )?response|response (?:body|header) inspection|delivery metrics|\bcharts?\b|failure alerts?|usage page|billing page|key rotation|key scopes?|key expiry|invite by email|email notifications?/i, why: 'feature that does not exist' },
  { pattern: /\btiers?\b|\bplans? (?:start|from)|\blogos?\b|counter of|events delivered so far/i, why: 'commercial proof or price' },
  { pattern: /complete API reference|quick ?start|vendor[- ]compatible|compatible with Svix/i, why: 'developer surface' },
];

/** Forbidden matches in one piece of text. */
export function forbiddenIn(text: string): { match: string; why: string }[] {
  return FORBIDDEN.flatMap((rule) => {
    const match = rule.pattern.exec(text);
    return match ? [{ match: match[0], why: rule.why }] : [];
  });
}
