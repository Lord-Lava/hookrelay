// The forbidden list of plan A.3.2 (the docs list plus the marketing extras) over the visible text
// of every built page. A registered claim, rendered verbatim, is exempt as a whole: that is how its
// honest negatives ("does not deliver exactly once") pass; nothing else is.
// Usage (from marketing-site/, after the build): node scripts/check-forbidden.ts [--dist dist]
import path from 'node:path';
import { parseArgs } from 'node:util';
import { distPages, report } from './lib/dist.ts';
import { visibleFragments } from './lib/text.ts';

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
];

export function forbiddenProblems(pages: Record<string, string>, claimTexts: readonly string[]): string[] {
  const problems: string[] = [];
  for (const [page, html] of Object.entries(pages)) {
    for (const fragment of visibleFragments(html)) {
      if (fragment.claim || claimTexts.some((claim) => claim.includes(fragment.text))) continue;
      for (const rule of FORBIDDEN) {
        const match = rule.pattern.exec(fragment.text);
        if (match) problems.push(`${page}: forbidden (${rule.why}) "${match[0]}" in "${fragment.text}"`);
      }
    }
  }
  return problems;
}

if (import.meta.main) {
  const { values } = parseArgs({ options: { dist: { type: 'string', default: 'dist' } } });
  const { claimStrings } = await import('./registry.ts');
  process.exitCode = report('check-forbidden', forbiddenProblems(distPages(path.resolve(values.dist)), claimStrings()));
}
