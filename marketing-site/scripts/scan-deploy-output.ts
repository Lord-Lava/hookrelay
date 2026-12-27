// The scan of marketing-deploy.yml's outputs, artefacts and logs (MW.5 requirement 4 of 2026-12-16):
// nothing the deploy workflow keeps or prints may hold a secret value or a token-bearing path. It
// fails on a manage or one-click link token (also as an unsubscribe path), a confirmation, follow-up
// or challenge token, a captured mail (its link fragments and unsubscribe headers), a key-ring entry, a
// bearer credential, a Cloudflare token assignment, a private key, a Turnstile secret, the mail provider's
// API key or event-signing secret, an e-mail address outside the reserved test domains, and any value
// listed in a sentinel file. Files, directories (recursively) and tar archives are read; known binary
// formats are skipped. Each finding is printed as its file and category only, never the match.
// Trivy's secret scanner (scripts/marketing-site-secret-scan.sh) runs beside it on the artefact.
// Usage: node scripts/scan-deploy-output.ts [--sentinels FILE] PATH...
import { closeSync, constants, fstatSync, openSync, readdirSync, readFileSync } from 'node:fs';
import path from 'node:path';
import { parseArgs } from 'node:util';
import { readEntries } from '../../docs-site/scripts/lib/tar.ts';
import { publishedVectors } from '../src/content/vectors.ts';

export const RULES: readonly { category: string; pattern: RegExp }[] = [
  { category: 'manage-or-one-click-token', pattern: /\b[mu]1\.\d+\.[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}\.\d+\.[A-Za-z0-9_-]{16,}/ },
  { category: 'unsubscribe-path-token', pattern: /\/api\/v1\/waitlist\/unsubscribe\/[A-Za-z0-9._-]{8,}/ },
  { category: 'link-fragment-token', pattern: /#token=[A-Za-z0-9._-]{16,}/ },
  { category: 'token-field', pattern: /"(?:token|followUpToken|manageToken|oneClickToken|challengeToken|confirmToken)"\s*:\s*"[^"]{8,}"/ },
  // A captured mail's header with its value (the Worker's code names the header, never a value), or a capture-sink row.
  { category: 'captured-mail', pattern: /List-Unsubscribe["']?\s*:\s*["']?<https?:\/\/|"body_ciphertext"\s*:\s*"?\[?[A-Za-z0-9]/ },
  { category: 'key-ring-entry', pattern: /"(?:dev|prev|prod)-\d+"\s*:\s*"[A-Za-z0-9_-]{43}"/ },
  { category: 'bearer-credential', pattern: /Authorization\s*:\s*Bearer\s+[A-Za-z0-9._~+/=-]{16,}/i },
  { category: 'cloudflare-token-assignment', pattern: /\b(?:CLOUDFLARE_API_TOKEN|MARKETING_CF_API_TOKEN|CF_API_TOKEN)\s*[=:]\s*["']?[A-Za-z0-9_-]{20,}/ },
  { category: 'private-key', pattern: /-----BEGIN [A-Z ]*PRIVATE KEY-----/ },
  { category: 'turnstile-secret', pattern: /\b0x4[A-Za-z0-9_-]{31,}\b/ },
  { category: 'mail-provider-key', pattern: /\bre_[A-Za-z0-9]{6,}_?[A-Za-z0-9]{16,}\b/ },
];

const CONTRACT_VECTORS = publishedVectors(readFileSync(path.resolve(import.meta.dirname, '..', 'contract', 'docs__receiving-webhooks.md'), 'utf8'));
/** Public webhook-signing test vectors shown on / and /playground/ (docs/receiving-webhooks.md section 8). */
const PUBLISHED_SIGNING_SECRETS: ReadonlySet<string> = new Set([
  CONTRACT_VECTORS.k1Secret, CONTRACT_VECTORS.k1LegacySecret, CONTRACT_VECTORS.k2Secret, CONTRACT_VECTORS.k2LegacySecret,
]);
const EVENT_SIGNING_SECRET = /\bwhsec_[A-Za-z0-9+/=_-]{20,}/g;

/** Whether `text` holds a `whsec_` signing secret other than the exact four published test vectors. */
export function unexpectedSigningSecret(text: string, allowed: ReadonlySet<string> = PUBLISHED_SIGNING_SECRETS): boolean {
  for (const match of text.matchAll(EVENT_SIGNING_SECRET)) if (!allowed.has(match[0])) return true;
  return false;
}

/** Domains an address may name in a deploy output: the reserved test domains and GitHub's noreply addresses. */
const ALLOWED_MAIL_DOMAIN = /(?:^|\.)(?:example\.(?:com|net|org)|example|test|invalid|localhost|noreply\.github\.com)$/i;
const ADDRESS = /[A-Za-z0-9._%+-]+@([A-Za-z0-9-]+(?:\.[A-Za-z0-9-]+)*\.[A-Za-z]{2,})\b/g;

/**
 * Whether `text` holds an e-mail address outside the allowed domains: an account name or the user's
 * address printed by Wrangler after an authentication error, or a real sign-up (MW.5 requirement 4).
 */
export function emailOutsideTestDomains(text: string): boolean {
  for (const match of text.matchAll(ADDRESS)) if (!ALLOWED_MAIL_DOMAIN.test(match[1]!)) return true;
  return false;
}

const BINARY = /\.(?:png|jpe?g|webp|avif|gif|ico|woff2?|ttf|otf|gz|br|zip)$/i;

export interface Finding { file: string; category: string }

/** The findings in one text (`name` labels them); sentinels are exact values that must never appear. */
export function scanText(name: string, text: string, sentinels: readonly string[] = []): Finding[] {
  const findings: Finding[] = [];
  for (const rule of RULES) if (rule.pattern.test(text)) findings.push({ file: name, category: rule.category });
  if (unexpectedSigningSecret(text)) findings.push({ file: name, category: 'event-signing-secret' });
  if (emailOutsideTestDomains(text)) findings.push({ file: name, category: 'email-address' });
  for (const sentinel of sentinels) if (sentinel.length >= 8 && text.includes(sentinel)) findings.push({ file: name, category: 'sentinel' });
  return findings;
}

/**
 * What `file` is, and its bytes when it is a regular file that the scan reads. The path is opened once,
 * without following a symbolic link or blocking on a FIFO, and inspected and read through that one
 * descriptor, so the bytes scanned are those of the file that was checked. A path that cannot be opened
 * throws: the scan fails rather than skip it.
 */
function inspect(file: string): { kind: 'symbolic-link' | 'directory' | 'other' } | { kind: 'file'; data: Buffer | null } {
  let descriptor: number;
  try {
    descriptor = openSync(file, constants.O_RDONLY | constants.O_NOFOLLOW | constants.O_NONBLOCK);
  } catch (error) {
    if ((error as NodeJS.ErrnoException).code === 'ELOOP') return { kind: 'symbolic-link' };
    throw error;
  }
  try {
    const stat = fstatSync(descriptor);
    if (stat.isDirectory()) return { kind: 'directory' };
    if (!stat.isFile()) return { kind: 'other' };
    return { kind: 'file', data: BINARY.test(file) ? null : readFileSync(descriptor) };
  } finally {
    closeSync(descriptor);
  }
}

/** The findings in files, directories and tar archives under `inputs`. */
export function scanPaths(inputs: readonly string[], sentinels: readonly string[] = []): Finding[] {
  const findings: Finding[] = [];
  const visit = (file: string) => {
    const found = inspect(file);
    if (found.kind === 'directory') {
      for (const name of readdirSync(file).sort()) visit(path.join(file, name));
    } else if (found.kind !== 'file') {
      findings.push({ file, category: found.kind === 'other' ? 'not-a-regular-file' : found.kind });
    } else if (found.data !== null && file.endsWith('.tar')) {
      for (const entry of readEntries(found.data)) {
        if (entry.type === 'file' && !BINARY.test(entry.path)) findings.push(...scanText(`${file}:${entry.path}`, entry.data!.toString('latin1'), sentinels));
      }
    } else if (found.data !== null) {
      findings.push(...scanText(file, found.data.toString('latin1'), sentinels));
    }
  };
  for (const input of inputs) visit(input);
  return findings;
}

if (import.meta.main) {
  const { values, positionals } = parseArgs({ allowPositionals: true, options: { sentinels: { type: 'string' } } });
  if (positionals.length === 0) {
    console.error('scan-deploy-output: usage: [--sentinels FILE] PATH...');
    process.exit(2);
  }
  const sentinels = values.sentinels === undefined ? [] : readFileSync(values.sentinels, 'utf8').split('\n').map((line) => line.trim()).filter(Boolean);
  const findings = scanPaths(positionals, sentinels);
  for (const finding of findings) console.error(`scan-deploy-output: ${finding.file}: ${finding.category}`);
  console.log(JSON.stringify({ scanned: positionals.length, findings: findings.length }));
  process.exitCode = findings.length === 0 ? 0 : 1;
}
