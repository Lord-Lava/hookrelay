// The publication scan of every built file (review finding R10, plan COPY-4): no IP address, email
// address, internal host name or private key in dist/, in any file type, including attributes,
// scripts and stylesheets. A match that occurs verbatim in a released contract file (a documented
// example) is allowed; the brand domain of src/config/site.ts is not a host name finding.
// Usage (from marketing-site/, after the build): node scripts/check-publication.ts [--dist dist]
import { readFileSync } from 'node:fs';
import path from 'node:path';
import { parseArgs } from 'node:util';
import { distFiles, report } from './lib/dist.ts';

export const PUBLICATION: readonly { pattern: RegExp; why: string }[] = [
  { pattern: /(?<![\d.])(?:(?:25[0-5]|2[0-4]\d|1?\d?\d)\.){3}(?:25[0-5]|2[0-4]\d|1?\d?\d)(?![\d.])/g, why: 'IPv4 address' },
  { pattern: /\b[0-9a-f]{1,4}(?::[0-9a-f]{1,4}){7}\b|\b(?:[0-9a-f]{1,4}:){1,6}:[0-9a-f]{1,4}\b/gi, why: 'IPv6 address' },
  { pattern: /[\w.+-]+@[a-z0-9-]+(?:\.[a-z0-9-]+)*\.[a-z]{2,}/gi, why: 'email address' },
  { pattern: /\b[\w-]+\.(?:internal|local|lan|corp|intra)\b|\blocalhost\b/gi, why: 'internal host name' },
  { pattern: /-----BEGIN [A-Z ]*PRIVATE KEY-----/g, why: 'private key' },
];

const TEXT = new Set(['.html', '.js', '.css', '.json', '.svg', '.txt', '.xml', '']);

export function publicationProblems(files: Readonly<Record<string, string>>, published: string): string[] {
  const problems: string[] = [];
  for (const [file, text] of Object.entries(files)) {
    for (const rule of PUBLICATION) {
      for (const match of text.matchAll(rule.pattern)) {
        if (published.includes(match[0])) continue;
        problems.push(`${file}: ${rule.why} "${match[0]}"`);
      }
    }
  }
  return problems;
}

if (import.meta.main) {
  const { values } = parseArgs({ options: { dist: { type: 'string', default: 'dist' } } });
  const root = path.resolve(values.dist);
  const { loadRef } = await import('./sync-contract.ts');
  const { contractFile } = await import('../src/content/contract.ts');
  const published = loadRef().files.map((file) => contractFile(file)).join('\n');
  const files = Object.fromEntries(distFiles(root).filter((file) => TEXT.has(path.extname(file)) && !file.startsWith('/fonts/'))
    .map((file) => [file, readFileSync(path.join(root, file), 'utf8')]));
  process.exitCode = report('check-publication', publicationProblems(files, published));
}
