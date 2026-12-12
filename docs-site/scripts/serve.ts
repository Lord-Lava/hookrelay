// A local static server for the end-to-end tests (docs/DEVELOPER_DOCS_PLAN.md Section 8.2,
// docs-site-e2e): serves dist/ on 127.0.0.1 and applies dist/_headers the way Cloudflare Pages
// documents it (path patterns with a trailing *, rules applied in file order and their values joined,
// "! Name" removing a header set by an earlier rule). It is a stand-in for the host in CI only;
// DD.5 checks Cloudflare's own behaviour after each deployment.
//
// Usage (from docs-site/): node scripts/serve.ts [--port 4321] [--dist DIR]
import { existsSync, readFileSync, statSync } from 'node:fs';
import { createServer, type Server } from 'node:http';
import path from 'node:path';
import { parseArgs } from 'node:util';
import { SITE_ROOT } from './lib/paths.ts';

export interface HeaderRule {
  pattern: string;
  set: [string, string][];
  remove: string[];
}

const TYPES: Record<string, string> = {
  '.html': 'text/html; charset=utf-8', '.js': 'text/javascript; charset=utf-8', '.css': 'text/css; charset=utf-8',
  '.json': 'application/json', '.svg': 'image/svg+xml', '.txt': 'text/plain; charset=utf-8', '.xml': 'application/xml',
  '.wasm': 'application/wasm', '.pagefind': 'application/octet-stream', '.pf_fragment': 'application/octet-stream',
  '.pf_index': 'application/octet-stream', '.pf_meta': 'application/octet-stream',
};

export function parseHeaders(text: string): HeaderRule[] {
  const rules: HeaderRule[] = [];
  for (const line of text.split('\n')) {
    if (line.trim() === '' || line.trimStart().startsWith('#')) continue;
    if (!line.startsWith(' ')) {
      rules.push({ pattern: line.trim(), set: [], remove: [] });
      continue;
    }
    const rule = rules.at(-1);
    if (!rule) throw new Error('_headers: a header line before the first path');
    const trimmed = line.trim();
    if (trimmed.startsWith('!')) {
      rule.remove.push(trimmed.slice(1).trim().toLowerCase());
    } else {
      const separator = trimmed.indexOf(':');
      rule.set.push([trimmed.slice(0, separator).trim(), trimmed.slice(separator + 1).trim()]);
    }
  }
  return rules;
}

function matches(pattern: string, pathname: string): boolean {
  const expression = new RegExp(`^${pattern.split('*').map((part) => part.replace(/[.+?^${}()|[\]\\]/g, '\\$&')).join('.*')}$`);
  return expression.test(pathname);
}

/** The response headers of one path (lower-case names). */
export function headersFor(rules: HeaderRule[], pathname: string): Map<string, string> {
  const headers = new Map<string, string>();
  for (const rule of rules.filter((candidate) => matches(candidate.pattern, pathname))) {
    for (const name of rule.remove) headers.delete(name);
    for (const [name, value] of rule.set) {
      const key = name.toLowerCase();
      headers.set(key, headers.has(key) ? `${headers.get(key)}, ${value}` : value);
    }
  }
  return headers;
}

export function serve(dist: string, port: number): Server {
  const rules = parseHeaders(readFileSync(path.join(dist, '_headers'), 'utf8'));
  return createServer((request, response) => {
    const pathname = decodeURIComponent(new URL(request.url ?? '/', 'http://localhost').pathname);
    let file = path.join(dist, pathname);
    if (!file.startsWith(dist) || pathname.includes('\0')) {
      response.writeHead(400).end();
      return;
    }
    if (existsSync(file) && statSync(file).isDirectory()) file = path.join(file, 'index.html');
    const found = existsSync(file) && statSync(file).isFile() && path.basename(file) !== '_headers';
    const served = found ? file : path.join(dist, '404.html');
    const headers = headersFor(rules, pathname);
    headers.set('content-type', TYPES[path.extname(served)] ?? 'application/octet-stream');
    response.writeHead(found ? 200 : 404, Object.fromEntries(headers));
    response.end(request.method === 'HEAD' ? undefined : readFileSync(served));
  }).listen(port, '127.0.0.1');
}

if (import.meta.main) {
  const { values } = parseArgs({ options: {
    port: { type: 'string', default: '4321' },
    dist: { type: 'string', default: path.join(SITE_ROOT, 'dist') },
  } });
  serve(path.resolve(values.dist), Number(values.port));
  console.log(`serving ${values.dist} on http://127.0.0.1:${values.port}/`);
}
