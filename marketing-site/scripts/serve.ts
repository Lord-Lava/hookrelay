// A local static server for the preview, the renders and the end-to-end tests: serves dist/ on
// 127.0.0.1 with the headers of dist/_headers applied (path patterns with a trailing *, rules in file
// order), as the static host will. Directory paths serve their index.html; a missing file is 404.
//
// Usage (from marketing-site/, after the build): node scripts/serve.ts [--port 4322] [--dist DIR]
import { existsSync, readFileSync, statSync } from 'node:fs';
import { createServer } from 'node:http';
import path from 'node:path';
import { parseArgs } from 'node:util';

const TYPES: Record<string, string> = {
  '.html': 'text/html; charset=utf-8', '.js': 'text/javascript; charset=utf-8', '.css': 'text/css; charset=utf-8',
  '.json': 'application/json', '.svg': 'image/svg+xml', '.txt': 'text/plain; charset=utf-8',
  '.woff2': 'font/woff2', '.xml': 'application/xml',
};

export interface HeaderRule {
  pattern: string;
  headers: [string, string][];
}

/** Parses Cloudflare's _headers format: a path line, then indented "Name: value" lines. */
export function parseHeaders(text: string): HeaderRule[] {
  const rules: HeaderRule[] = [];
  for (const raw of text.split('\n')) {
    if (raw.trim() === '' || raw.trimStart().startsWith('#')) continue;
    if (!/^\s/.test(raw)) {
      rules.push({ pattern: raw.trim(), headers: [] });
      continue;
    }
    const rule = rules.at(-1);
    const separator = raw.indexOf(':');
    if (rule === undefined || separator < 0) throw new Error(`_headers: unexpected line "${raw.trim()}"`);
    rule.headers.push([raw.slice(0, separator).trim(), raw.slice(separator + 1).trim()]);
  }
  return rules;
}

function matches(pattern: string, pathname: string): boolean {
  const expression = new RegExp(`^${pattern.split('*').map((part) => part.replace(/[.+?^${}()|[\]\\]/g, '\\$&')).join('.*')}$`);
  return expression.test(pathname);
}

export function headersFor(rules: HeaderRule[], pathname: string): Map<string, string> {
  const headers = new Map<string, string>();
  for (const rule of rules.filter((candidate) => matches(candidate.pattern, pathname))) {
    for (const [name, value] of rule.headers) headers.set(name, value);
  }
  return headers;
}

function main(): void {
  const { values } = parseArgs({ options: { port: { type: 'string', default: '4322' }, dist: { type: 'string', default: 'dist' } } });
  const root = path.resolve(values.dist);
  const rules = parseHeaders(readFileSync(path.join(root, '_headers'), 'utf8'));
  const server = createServer((request, response) => {
    const url = new URL(request.url ?? '/', 'http://127.0.0.1');
    let pathname = decodeURIComponent(url.pathname);
    let file = path.join(root, pathname);
    if (!file.startsWith(root)) {
      response.writeHead(400).end();
      return;
    }
    if (existsSync(file) && statSync(file).isDirectory()) file = path.join(file, 'index.html');
    let status = 200;
    if (!existsSync(file) || path.basename(file) === '_headers') {
      status = 404;
      file = path.join(root, '404.html');
      pathname = '/404.html';
    }
    const headers = headersFor(rules, pathname);
    const body = existsSync(file) ? readFileSync(file) : Buffer.from('Not found\n');
    headers.set('Content-Type', TYPES[path.extname(file)] ?? 'application/octet-stream');
    response.writeHead(status, Object.fromEntries(headers));
    response.end(request.method === 'HEAD' ? undefined : body);
  });
  server.listen(Number(values.port), '127.0.0.1', () => {
    console.log(`serving ${root} on http://127.0.0.1:${values.port}/`);
  });
}

if (import.meta.main) main();
