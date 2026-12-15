// The publication scanner of plan COPY-4 over every built file (maintainer review F04): internal paths,
// ADR, step and decision identifiers, internal hosts, IP literals, secret shapes, unpublished email
// addresses, and the product's hosting provider, region and zone names outside /privacy. Every file
// type is scanned, attributes, scripts and stylesheets included. COPY4_CATEGORIES maps each COPY-4
// category to its rules and PUBLICATION_FIXTURES gives each category fixtures that must be reported
// and fixtures that must pass; test/publication.test.ts runs them all.
//
// Allowed: a match that occurs verbatim in a released contract file (a documented example such as
// the test-vector secret or receiver@example.com), IP literals in the documentation ranges (RFC 5737
// and RFC 3849), and provider or region names on /privacy, which names its processors and locations
// as counsel requires (PRIV-8). A host under the brand domain must be one of the public hosts of
// src/config/site.ts (none yet). The internal path and identifier patterns are the docs-site's own
// (docs-site/scripts/lib/internal-references.ts, imported read-only, plan 12.4) plus the marketing
// plan's step and decision identifiers. The built tree is also scanned by Trivy's secret scanner
// (scripts/marketing-site-secret-scan.sh in the repository's scripts/).
// Usage (from marketing-site/, after the build): node scripts/check-publication.ts [--dist dist]
import { readFileSync } from 'node:fs';
import path from 'node:path';
import { parseArgs } from 'node:util';
import { INTERNAL_ID_PATTERNS, INTERNAL_PATH_PATTERNS } from '../../docs-site/scripts/lib/internal-references.ts';
import { brand } from '../src/config/site.ts';
import { distFiles, report } from './lib/dist.ts';

// The private operations repository and the hand-over directory, named after the product.
const OPS = `${brand.productName.toLowerCase()}-(?:ops|transfer)`;

/** The categories of COPY-4, each with the requirement text it stands for. */
export const COPY4_CATEGORIES = {
  'internal-path': 'internal paths (engineering documents, repository paths, workstation and temporary paths)',
  'adr-id': 'ADR identifiers',
  'step-id': 'implementation-step and decision identifiers',
  'internal-host': 'internal host names',
  'ip-literal': 'IP literals',
  'secret-shape': 'secret shapes',
  'unpublished-contact': 'unpublished email addresses',
  'provider-region': "the product's hosting provider, region and zone names outside /privacy",
} as const;
export type Category = keyof typeof COPY4_CATEGORIES;

export interface Rule {
  id: string;
  category: Category;
  pattern: RegExp;
}

export interface Context {
  /** The released contract's text: a match it contains verbatim is a published example. */
  published: string;
  /** The contract files' repository paths (listings name them in data-source; they are public). */
  publishedPaths?: readonly string[];
}

const fromDocs = (patterns: readonly (readonly [string, RegExp])[], category: Category): Rule[] =>
  patterns.map(([id, pattern]) => ({ id: `docs-${id}`, category, pattern }));

export const PUBLICATION_RULES: readonly Rule[] = [
  ...fromDocs(INTERNAL_PATH_PATTERNS, 'internal-path'),
  { id: 'workstation-path', category: 'internal-path', pattern: /(?:\/Users\/|\/home\/|\/tmp\/|\/var\/folders\/|file:\/\/|\b[A-Z]:\\(?:Users|Windows)\\)/g },
  { id: 'repository-path', category: 'internal-path', pattern: /(?<![\w.-])(?:marketing-site|docs-site|frontend|backend|\.github)\/[\w./-]+/g },
  { id: 'operations-record', category: 'internal-path', pattern: new RegExp(`\\b(?:pending-decisions|${OPS})\\b`, 'g') },
  ...fromDocs(INTERNAL_ID_PATTERNS.filter(([id]) => id === 'adr-number'), 'adr-id'),
  ...fromDocs(INTERNAL_ID_PATTERNS.filter(([id]) => id !== 'adr-number'), 'step-id'),
  // The marketing plan's steps and decisions: MW.2, MW.10, MW-Q32, MW-D13.
  { id: 'marketing-step-or-decision', category: 'step-id', pattern: /\bMW(?:\.\d{1,2}[a-z]?|-[QD]\d{1,2}(?:\.\d)?)\b/g },
  { id: 'internal-host', category: 'internal-host', pattern: /\b[\w-]+\.(?:internal|local|lan|corp|intra|svc)\b|\blocalhost\b|\bhr-beta\b|\b(?:[\w-]+\.)*cloudapp\.azure\.com\b/gi },
  { id: 'ipv4-literal', category: 'ip-literal', pattern: /(?<![\w.])(?:(?:25[0-5]|2[0-4]\d|1?\d?\d)\.){3}(?:25[0-5]|2[0-4]\d|1?\d?\d)(?![\w.])/g },
  { id: 'ipv6-literal', category: 'ip-literal', pattern: /(?<![\w:.])(?:(?:[0-9a-f]{1,4}:){7}[0-9a-f]{1,4}|(?:[0-9a-f]{1,4}(?::[0-9a-f]{1,4}){0,6})?::(?:[0-9a-f]{1,4}(?::[0-9a-f]{1,4}){0,6})?)(?![\w:])/gi },
  { id: 'pem-block', category: 'secret-shape', pattern: /-----BEGIN [A-Z0-9 ]+-----/g },
  { id: 'jwt', category: 'secret-shape', pattern: /\beyJ[A-Za-z0-9_-]{8,}\.eyJ[A-Za-z0-9_-]{8,}\.[A-Za-z0-9_-]{8,}/g },
  { id: 'aws-access-key', category: 'secret-shape', pattern: /\b(?:AKIA|ASIA)[0-9A-Z]{16}\b/g },
  { id: 'github-token', category: 'secret-shape', pattern: /\b(?:gh[pousr]_[A-Za-z0-9]{36,}|github_pat_[A-Za-z0-9_]{60,})\b/g },
  { id: 'google-api-key', category: 'secret-shape', pattern: /\bAIza[0-9A-Za-z_-]{35}\b/g },
  { id: 'slack-token', category: 'secret-shape', pattern: /\bxox[abprs]-[A-Za-z0-9-]{10,}/g },
  { id: 'stripe-key', category: 'secret-shape', pattern: /\b(?:sk|rk)_live_[A-Za-z0-9]{16,}/g },
  { id: 'credential-assignment', category: 'secret-shape', pattern: /\b(?:AccountKey|SharedAccessKey|client_secret|password|api[_-]?key|token)\s*[=:]\s*["']?[A-Za-z0-9+/=_-]{16,}/gi },
  { id: 'api-key', category: 'secret-shape', pattern: /\bhr_live_[A-Za-z0-9_-]+/g },
  { id: 'signing-secret', category: 'secret-shape', pattern: /\bwhsec_[A-Za-z0-9+/=_-]{8,}/g },
  { id: 'email-address', category: 'unpublished-contact', pattern: /\b[A-Za-z0-9._%+-]+@[A-Za-z0-9-]+(?:\.[A-Za-z0-9-]+)*\.[A-Za-z]{2,}\b/g },
  { id: 'provider-or-region', category: 'provider-region', pattern: /\b(?:Azure|AWS|Amazon Web Services|GCP|Google Cloud|Hetzner|DigitalOcean|Cloudflare|Central India|South India|West India|Mumbai|Pune|Chennai|eastus2?|westeurope|northeurope|centralindia|southindia|westindia|ap-south-1|availability zone)\b/gi },
];

/** The fixtures of every category: text that must be reported and text that must pass. */
export const PUBLICATION_FIXTURES: Record<Category, { reported: { text: string; file?: string }[]; allowed: { text: string; file?: string }[] }> = {
  'internal-path': {
    reported: [{ text: 'See docs/runbooks/x.md' }, { text: 'built in /Users/someone/x' }, { text: 'src: marketing-site/src/x.ts' }, { text: 'logged in pending-decisions' }, { text: `see ${brand.productName.toLowerCase()}-ops` }, { text: 'AUTH_PLAN.md' }],
    allowed: [{ text: '<a href="/how-it-works/">How it works</a>' }, { text: '<pre data-source="docs/receiving-webhooks.md">' }],
  },
  'adr-id': { reported: [{ text: 'per ADR-039' }], allowed: [{ text: 'ADR is not a number here' }] },
  'step-id': {
    reported: [{ text: 'lands in MW.4' }, { text: 'decision MW-Q32' }, { text: 'step DD.5' }, { text: 'R8.5' }, { text: 'D-DD25' }, { text: '<p title="M-3">' }],
    allowed: [{ text: 'Node.js 26.15.0 and Astro 7.5.1' }, { text: '<path d="M-3 0 L-1 2" />', file: '/index.html' }],
  },
  'internal-host': {
    reported: [{ text: 'http://localhost:4322' }, { text: 'db.internal' }, { text: 'hr-beta' }, { text: 'x.centralindia.cloudapp.azure.com', file: '/privacy/index.html' }],
    allowed: [{ text: 'a local copy' }],
  },
  'ip-literal': {
    reported: [{ text: 'data-x="10.0.0.12"' }, { text: '/* fe80::1:2:3 */', file: '/a.css' }],
    allowed: [{ text: 'version 1.2.3' }, { text: 'Astro 7.5.1, Node.js 26.15.0' }],
  },
  'secret-shape': {
    reported: [
      { text: '-----BEGIN RSA PRIVATE KEY-----' }, { text: 'AKIAABCDEFGHIJKLMNOP' }, { text: 'ghp_abcdefghijklmnopqrstuvwxyz0123456789AB' },
      { text: 'eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiIxMjM0NTYifQ.abcdefghijkl' }, { text: 'hr_live_abc123_def' },
      { text: 'whsec_c2VjcmV0c2VjcmV0c2VjcmV0' }, { text: 'password = "abcdefghijklmnop1234"', file: '/a.js' },
    ],
    allowed: [{ text: 'whsec_AQIDBAUGBwgJCgsMDQ4PEBESExQVFhcYGRobHB0eHyA=' }, { text: 'Keys stored as hashes' }],
  },
  'unpublished-contact': {
    reported: [{ text: 'ops@example.org' }, { text: 'mailto:someone@example.net' }],
    allowed: [{ text: 'receiver@example.com' }],
  },
  'provider-region': {
    reported: [{ text: 'Hosted on Azure' }, { text: 'in Central India', file: '/_headers' }, { text: 'ap-south-1', file: '/a.js' }],
    allowed: [{ text: 'Processed on Azure in Central India.', file: '/privacy/index.html' }],
  },
};

const DOCUMENTATION_V4 = [[192, 0, 2], [198, 51, 100], [203, 0, 113]];

function allowed(rule: Rule, match: string, file: string, context: Context): boolean {
  if (context.published.includes(match)) return true;
  if (rule.category === 'internal-path' && (context.publishedPaths ?? []).includes(match)) return true;
  if (rule.id === 'ipv4-literal') {
    const octets = match.split('.').map(Number);
    return DOCUMENTATION_V4.some((prefix) => prefix.every((value, index) => octets[index] === value));
  }
  if (rule.id === 'ipv6-literal') return !/[0-9a-f]/i.test(match.replace(/:/g, '')) || /^2001:db8:/i.test(match);
  if (rule.category === 'provider-region') return file === '/privacy/index.html';
  return false;
}

/**
 * The text a scan reads: in markup, SVG geometry (d, points, viewBox, transform) is blanked, since
 * path data such as "M-3" or "L-1" is drawing commands, not identifiers.
 */
export function scannedText(file: string, text: string): string {
  if (!/\.(?:html|svg)$/.test(file)) return text;
  return text.replace(/\s(?:d|points|viewBox|transform)="[^"]*"/g, ' ');
}

export function publicationProblems(files: Readonly<Record<string, string>>, context: Context): string[] {
  const problems: string[] = [];
  for (const [file, raw] of Object.entries(files)) {
    const text = scannedText(file, raw);
    for (const rule of PUBLICATION_RULES) {
      for (const match of text.matchAll(rule.pattern)) {
        if (allowed(rule, match[0], file, context)) continue;
        problems.push(`${file}: [${rule.category}] ${rule.id} "${match[0].slice(0, 80)}"`);
      }
    }
  }
  return problems;
}

/** Host names under the brand domain other than the public hosts the site may name (re-review N5). */
export function brandHostProblems(files: Readonly<Record<string, string>>, domain: string, publicHosts: readonly string[]): string[] {
  const escaped = domain.replace(/[.*+?^${}()|[\]\\]/g, '\\$&');
  const pattern = new RegExp(`\\b(?:[a-z0-9-]+\\.)+${escaped}\\b`, 'gi');
  return Object.entries(files).flatMap(([file, text]) => [...text.matchAll(pattern)]
    .filter((match) => !publicHosts.includes(match[0].toLowerCase()))
    .map((match) => `${file}: host "${match[0]}" under the brand domain is not one of the public hosts`));
}

const TEXT = new Set(['.html', '.js', '.css', '.json', '.svg', '.txt', '.xml', '']);

if (import.meta.main) {
  const { values } = parseArgs({ options: { dist: { type: 'string', default: 'dist' } } });
  const root = path.resolve(values.dist);
  const { loadRef } = await import('./sync-contract.ts');
  const { contractFile } = await import('../src/content/contract.ts');
  const published = loadRef().files.map((file) => contractFile(file)).join('\n');
  // Every text file; the font files are binary and checked against SHA256SUMS instead.
  const files = Object.fromEntries(distFiles(root).filter((file) => TEXT.has(path.extname(file)) && !file.startsWith('/fonts/'))
    .map((file) => [file, readFileSync(path.join(root, file), 'utf8')]));
  const { publicHosts } = await import('../src/config/site.ts');
  process.exitCode = report('check-publication', [...publicationProblems(files, { published, publishedPaths: loadRef().files }), ...brandHostProblems(files, brand.domain, publicHosts)]);
}
