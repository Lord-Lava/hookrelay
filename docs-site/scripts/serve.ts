// A local static server for the end-to-end tests and the Lighthouse run (docs/DEVELOPER_DOCS_PLAN.md
// Section 8.2, docs-site-e2e): serves dist/ on 127.0.0.1 and applies dist/_headers the way Cloudflare
// Pages documents it (path patterns with a trailing *, rules applied in file order and their values
// joined, "! Name" removing a header set by an earlier rule). Text responses are gzip-compressed when
// the client accepts it, as the host compresses them, so Lighthouse measures transferred bytes as a
// reader receives them. It is a stand-in for the host in CI only; DD.5 checks Cloudflare's own
// behaviour after each deployment.
//
// Usage (from docs-site/): node scripts/serve.ts [--port 4321] [--dist DIR]
import { existsSync, readFileSync, statSync } from 'node:fs';
import { createServer, type Server } from 'node:http';
import { gzipSync } from 'node:zlib';
import path from 'node:path';
import { parseArgs } from 'node:util';
import { parseHeaders, type HeaderRule } from './lib/headers-policy.ts';
import { SITE_ROOT } from './lib/paths.ts';

export { parseHeaders };

const TYPES: Record<string, string> = {
  '.html': 'text/html; charset=utf-8', '.js': 'text/javascript; charset=utf-8', '.css': 'text/css; charset=utf-8',
  '.json': 'application/json', '.svg': 'image/svg+xml', '.txt': 'text/plain; charset=utf-8', '.xml': 'application/xml',
  '.wasm': 'application/wasm', '.pagefind': 'application/octet-stream', '.pf_fragment': 'application/octet-stream',
  '.pf_index': 'application/octet-stream', '.pf_meta': 'application/octet-stream',
};

/** Media types the server compresses (text; the WebAssembly and Pagefind data are compressed or binary already). */
const COMPRESSIBLE = new Set(['.html', '.js', '.css', '.json', '.svg', '.txt', '.xml']);

/** Whether a response of this file should be gzip-compressed for a client with this Accept-Encoding. */
export function compresses(file: string, acceptEncoding: string | undefined): boolean {
  return COMPRESSIBLE.has(path.extname(file)) && /(?:^|,)\s*gzip\s*(?:;\s*q=(?!0(?:\.0*)?\s*(?:,|$))[\d.]+)?\s*(?:,|$)/i.test(acceptEncoding ?? '');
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

/**
 * The file under dist/ that a decoded request path names, or null when the path leaves dist/ (a
 * `..` segment, also one spelled %2F-encoded, that ends in dist/'s parent or in a sibling directory
 * whose name starts with dist/'s) or contains a NUL byte.
 */
export function fileFor(dist: string, pathname: string): string | null {
  if (pathname.includes('\0')) return null;
  const file = path.join(dist, pathname);
  const relative = path.relative(dist, file);
  if (relative === '') return file;
  return relative.split(path.sep)[0] === '..' || path.isAbsolute(relative) ? null : file;
}

export function serve(dist: string, port: number): Server {
  const rules = parseHeaders(readFileSync(path.join(dist, '_headers'), 'utf8'));
  return createServer((request, response) => {
    const pathname = decodeURIComponent(new URL(request.url ?? '/', 'http://localhost').pathname);
    let file = fileFor(dist, pathname);
    if (file === null) {
      response.writeHead(400).end();
      return;
    }
    if (existsSync(file) && statSync(file).isDirectory()) file = path.join(file, 'index.html');
    const found = existsSync(file) && statSync(file).isFile() && path.basename(file) !== '_headers';
    const served = found ? file : path.join(dist, '404.html');
    const headers = headersFor(rules, pathname);
    headers.set('content-type', TYPES[path.extname(served)] ?? 'application/octet-stream');
    let body = readFileSync(served);
    if (compresses(served, request.headers['accept-encoding'])) {
      body = gzipSync(body);
      headers.set('content-encoding', 'gzip');
      headers.set('vary', 'Accept-Encoding');
    }
    response.writeHead(found ? 200 : 404, Object.fromEntries(headers));
    response.end(request.method === 'HEAD' ? undefined : body);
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
