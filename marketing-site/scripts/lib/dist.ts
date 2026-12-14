// Reads the built pages of dist/ as a map of route file (for example /faq/index.html) to HTML, and
// lists every file.
import { readdirSync, readFileSync } from 'node:fs';
import path from 'node:path';

export function distFiles(root: string, directory = root): string[] {
  return readdirSync(directory, { withFileTypes: true }).flatMap((entry) => {
    const full = path.join(directory, entry.name);
    return entry.isDirectory() ? distFiles(root, full) : [`/${path.relative(root, full).split(path.sep).join('/')}`];
  });
}

export function distPages(root: string): Record<string, string> {
  return Object.fromEntries(distFiles(root).filter((file) => file.endsWith('.html'))
    .map((file) => [file, readFileSync(path.join(root, file), 'utf8')]));
}

export function report(name: string, problems: readonly string[]): number {
  if (problems.length > 0) {
    console.error(problems.join('\n'));
    console.error(`${name}: ${problems.length} problem(s)`);
    return 1;
  }
  console.log(`${name}: OK`);
  return 0;
}
