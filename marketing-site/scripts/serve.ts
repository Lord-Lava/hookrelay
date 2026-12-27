// A local static server for the preview, the renders and the end-to-end tests: serves dist/ on
// 127.0.0.1 with the headers of dist/_headers applied as the static host applies them (path patterns
// where * matches any characters; every matching rule in file order; a "! Name" line removes the
// header that earlier rules set; a header that two rules set is joined with a comma, as Workers static
// assets do). Directory paths serve their index.html; a missing file is 404.
//
// Text responses are gzip-compressed when the client accepts it, as the static host compresses
// them, so budgets are measured on the bytes a reader receives.
//
// For the end-to-end tests only, --webkit-without-opener-policy leaves Cross-Origin-Opener-Policy out
// of the responses to WebKit (OPENER_POLICY below says why); every other browser gets it.
//
// Usage (from marketing-site/, after the build):
//   node scripts/serve.ts [--port 4322] [--dist DIR] [--webkit-without-opener-policy]
import { existsSync, readFileSync, statSync } from 'node:fs';
import { createServer, type Server } from 'node:http';
import { gzipSync } from 'node:zlib';
import path from 'node:path';
import { parseArgs } from 'node:util';

const TYPES: Record<string, string> = {
  '.html': 'text/html; charset=utf-8', '.js': 'text/javascript; charset=utf-8', '.css': 'text/css; charset=utf-8',
  '.json': 'application/json', '.svg': 'image/svg+xml', '.txt': 'text/plain; charset=utf-8',
  '.woff2': 'font/woff2', '.xml': 'application/xml', '.png': 'image/png',
};

export interface HeaderRule {
  pattern: string;
  headers: [string, string][];
  /** Header names this rule detaches ("! Name"), applied before its own headers. */
  unset: string[];
}

/** Parses Cloudflare's _headers format: a path line, then indented "Name: value" or "! Name" lines. */
export function parseHeaders(text: string): HeaderRule[] {
  const rules: HeaderRule[] = [];
  for (const raw of text.split('\n')) {
    if (raw.trim() === '' || raw.trimStart().startsWith('#')) continue;
    if (!/^\s/.test(raw)) {
      rules.push({ pattern: raw.trim(), headers: [], unset: [] });
      continue;
    }
    const rule = rules.at(-1);
    if (rule !== undefined && raw.trim().startsWith('! ')) {
      rule.unset.push(raw.trim().slice(2).trim());
      continue;
    }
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
  const set = new Set<string>();
  const key = (name: string) => [...headers.keys()].find((existing) => existing.toLowerCase() === name.toLowerCase());
  for (const rule of rules.filter((candidate) => matches(candidate.pattern, pathname))) {
    for (const name of rule.unset) {
      const existing = key(name);
      if (existing !== undefined) headers.delete(existing);
    }
    for (const [name, value] of rule.headers) {
      const existing = key(name);
      if (set.has(name.toLowerCase()) && existing !== undefined) headers.set(existing, `${headers.get(existing)}, ${value}`);
      else headers.set(existing ?? name, value);
      set.add(name.toLowerCase());
    }
  }
  return headers;
}

const COMPRESSIBLE = new Set(['.html', '.js', '.css', '.json', '.svg', '.txt', '.xml']);

/** The one CSP directive the loopback preview drops (announced when the server starts). */
export const LOOPBACK_DROPPED_DIRECTIVE = 'upgrade-insecure-requests';

export function loopbackPolicy(policy: string): string {
  return policy.split(';').map((directive) => directive.trim()).filter((directive) => directive !== LOOPBACK_DROPPED_DIRECTIVE && directive !== '').join('; ');
}

/**
 * The header the end-to-end server leaves out for WebKit. A new page is about:blank, so with this
 * header its first navigation moves to a new browsing context group, which WebKit does by handing the
 * response to a second web process. Now and then the WebKit build of Playwright 1.65.2 cancels the load
 * during that hand-over, before Playwright has seen the request, and Playwright drops the cancellation:
 * page.goto then waits for its whole timeout on a blank page. Without the header there is no hand-over.
 */
export const OPENER_POLICY = 'Cross-Origin-Opener-Policy';

/** Whether a User-Agent is WebKit's own (Chromium's also names AppleWebKit). */
export function isWebKit(userAgent: string): boolean {
  return userAgent.includes('AppleWebKit/') && !/Chrom(?:e|ium)\//.test(userAgent);
}

export interface ServeOptions {
  webkitWithoutOpenerPolicy?: boolean;
}

/** Serves a built directory on 127.0.0.1 (port 0: any free port). */
export function serve(dist: string, port: number, { webkitWithoutOpenerPolicy = false }: ServeOptions = {}): Server {
  const root = path.resolve(dist);
  const rules = parseHeaders(readFileSync(path.join(root, '_headers'), 'utf8'));
  const server = createServer((request, response) => {
    const url = new URL(request.url ?? '/', 'http://127.0.0.1');
    let pathname: string;
    try {
      pathname = decodeURIComponent(url.pathname);
    } catch {
      response.writeHead(400).end();
      return;
    }
    let file = path.join(root, pathname);
    // A path that resolves outside the served directory ("..", or a sibling such as dist-old) is refused.
    if (file !== root && !file.startsWith(root + path.sep)) {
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
    // The loopback server speaks plain HTTP, and WebKit applies upgrade-insecure-requests even to
    // 127.0.0.1, so the local copy of the policy drops that one directive; the host serves
    // _headers unchanged over HTTPS (test/serve.test.ts checks the committed file keeps it).
    const policy = headers.get('Content-Security-Policy');
    if (policy !== undefined) headers.set('Content-Security-Policy', loopbackPolicy(policy));
    if (webkitWithoutOpenerPolicy && isWebKit(request.headers['user-agent'] ?? '')) headers.delete(OPENER_POLICY);
    let body = existsSync(file) ? readFileSync(file) : Buffer.from('Not found\n');
    headers.set('Content-Type', TYPES[path.extname(file)] ?? 'application/octet-stream');
    if (COMPRESSIBLE.has(path.extname(file)) && /\bgzip\b/.test(String(request.headers['accept-encoding'] ?? ''))) {
      body = gzipSync(body);
      headers.set('Content-Encoding', 'gzip');
      headers.set('Vary', 'Accept-Encoding');
    }
    response.writeHead(status, Object.fromEntries(headers));
    response.end(request.method === 'HEAD' ? undefined : body);
  });
  server.listen(port, '127.0.0.1');
  return server;
}

function main(): void {
  const { values } = parseArgs({
    options: {
      port: { type: 'string', default: '4322' },
      dist: { type: 'string', default: 'dist' },
      'webkit-without-opener-policy': { type: 'boolean', default: false },
    },
  });
  const webkitWithoutOpenerPolicy = values['webkit-without-opener-policy'];
  const server = serve(values.dist, Number(values.port), { webkitWithoutOpenerPolicy });
  server.on('listening', () => {
    console.log(`serving ${path.resolve(values.dist)} on http://127.0.0.1:${values.port}/`);
    console.log(`local preview only: the CSP of _headers is served without ${LOOPBACK_DROPPED_DIRECTIVE} (plain HTTP on loopback); the host serves it unchanged`);
    if (webkitWithoutOpenerPolicy) console.log(`end-to-end tests only: WebKit is served without ${OPENER_POLICY}`);
  });
}

if (import.meta.main) main();
