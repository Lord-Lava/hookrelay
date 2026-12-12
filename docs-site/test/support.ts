// Fixture helpers for the checks' unit tests: throwaway directory trees in the OS temp directory.
import { mkdirSync, mkdtempSync, rmSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import path from 'node:path';
import { after } from 'node:test';
import type { PublicSources } from '../scripts/lib/sources.ts';

const created: string[] = [];
after(() => created.forEach((directory) => rmSync(directory, { recursive: true, force: true })));

/** Writes files (relative path -> content) under a new temporary directory and returns it. */
export function tree(files: Record<string, string | Buffer>): string {
  const root = mkdtempSync(path.join(tmpdir(), 'docs-site-test-'));
  created.push(root);
  for (const [relative, content] of Object.entries(files)) {
    const file = path.join(root, relative);
    mkdirSync(path.dirname(file), { recursive: true });
    writeFileSync(file, content);
  }
  return root;
}

export function sources(overrides: Partial<PublicSources> = {}): PublicSources {
  return {
    pages: [{ file: 'docs-site/src/content/docs/index.mdx', route: '/' }],
    generatedRoutes: ['/404.html'],
    published: ['docs/receiving-webhooks.md'],
    checkOnly: [],
    repositoryLinks: ['SECURITY.md', 'LICENSE'],
    externalHosts: ['www.standardwebhooks.com'],
    outputs: ['_astro/', 'release.json'],
    ...overrides,
  };
}

/** A page as Starlight emits it, reduced to what the checks read. */
export function page(body: string, title = 'Page'): string {
  return `<!doctype html><html><head><title>${title}</title><meta name="description" content="A page."></head><body>${body}</body></html>`;
}
