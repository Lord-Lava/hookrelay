// The changelog check (docs/DEVELOPER_DOCS_PLAN.md Sections 5.8 and 6.1, step DD.4; D-DD24).
//
// Usage (from docs-site/, after the build): node scripts/check-changelog.ts [--dist DIR]
//
// Every documented release tag has an entry: each tag vX.Y.Z of the repository from FIRST_DOCUMENTED
// (v0.3.1, D-DD24) up to the build's release (for an unreleased preview: up to the newest tag) needs
// src/content/docs/changelog/vX.Y.Z.md. Each entry's frontmatter names its release (`release`,
// `title`, `since` and `slug` agree with the file name) and the contract version it documents
// (`contractVersion`), which must equal info.version of docs/openapi.yaml at that tag (an entry of a
// release not tagged yet: of the docs commit's contract); its sections are only the headings Added,
// Changed, Deprecated, Removed, Fixed and Security, at least one, each once and in that order. The
// built changelog page lists exactly the entries of the build's release range (data-release), and
// each of them is built. The tags come from git, so the checkout must have them (CI fetches the
// whole history); no tag at all fails rather than passing for want of one.
import { execFileSync } from 'node:child_process';
import { readdirSync, readFileSync } from 'node:fs';
import path from 'node:path';
import { parseArgs } from 'node:util';
import { parse } from 'yaml';
import { REPO_ROOT, SITE_ROOT, report } from './lib/paths.ts';
import { readRegularFile } from './lib/regular-file.ts';
import { builtTag } from './lib/sources.ts';
import { compareVersions, frontmatterRange, inRelease } from '../src/release-filter.ts';

/** The first documented release (D-DD24): no earlier tag contains the documentation site. */
export const FIRST_DOCUMENTED = 'v0.3.1';
export const SECTIONS = ['Added', 'Changed', 'Deprecated', 'Removed', 'Fixed', 'Security'] as const;
export const CHANGELOG_DIRECTORY = path.join(SITE_ROOT, 'src', 'content', 'docs', 'changelog');
const TAG = /^v\d+\.\d+\.\d+$/;

export interface ChangelogEntry {
  /** The file name, such as v0.3.1.md. */
  file: string;
  source: string;
}

export interface ChangelogInputs {
  entries: ChangelogEntry[];
  /** Every release tag of the repository. */
  tags: string[];
  /** The build's release (null: an unreleased preview). */
  release: string | null;
  /** tag -> info.version of its contract; `current` is the docs commit's own contract version. */
  contractVersions: Record<string, string>;
  current: string;
  /** The built changelog page, or undefined when it was not built. */
  changelogPage?: string;
  /** The built routes of the build. */
  builtRoutes: Set<string>;
}

function frontmatter(source: string): Record<string, unknown> {
  const block = /^---\r?\n([\s\S]*?)\r?\n---(?:\r?\n|$)/.exec(source)?.[1];
  return block === undefined ? {} : (parse(block) as Record<string, unknown>) ?? {};
}

/** The tags that need an entry: from FIRST_DOCUMENTED up to the bound, oldest first. */
export function documentedTags(tags: readonly string[], release: string | null): string[] {
  const valid = tags.filter((tag) => TAG.test(tag)).sort(compareVersions);
  const bound = release ?? valid[valid.length - 1];
  if (bound === undefined) return [];
  return valid.filter((tag) => compareVersions(tag, FIRST_DOCUMENTED) >= 0 && compareVersions(tag, bound) <= 0);
}

export function check(inputs: ChangelogInputs): string[] {
  const problems: string[] = [];
  const add = (problem: string) => problems.push(`changelog: ${problem}`);
  if (inputs.tags.filter((tag) => TAG.test(tag)).length === 0) {
    add('the repository has no release tag; fetch the tags (the changelog needs an entry per documented tag)');
  }
  const releases = new Map<string, ChangelogEntry>();
  for (const entry of inputs.entries) {
    const name = entry.file.replace(/\.mdx?$/, '');
    const data = frontmatter(entry.source);
    if (!TAG.test(name)) {
      add(`${entry.file} is not named after a release tag vX.Y.Z`);
      continue;
    }
    releases.set(name, entry);
    const version = name.slice(1);
    if (data.release !== name) add(`${entry.file}: release must be ${name}`);
    if (data.title !== name) add(`${entry.file}: title must be ${name}`);
    if (String(data.since) !== version) add(`${entry.file}: since must be ${version}`);
    if (data.slug !== `changelog/${name}`) add(`${entry.file}: slug must be changelog/${name}`);
    if (data.until !== undefined) add(`${entry.file}: a changelog entry has no until`);
    const expected = inputs.tags.includes(name) ? inputs.contractVersions[name] : inputs.current;
    if (typeof data.contractVersion !== 'string' || data.contractVersion !== expected) {
      add(`${entry.file}: contractVersion is ${String(data.contractVersion)}, but ${inputs.tags.includes(name) ? `the contract at ${name}` : "the docs commit's contract"} has ${expected}`);
    }
    const headings = [...entry.source.matchAll(/^## (.+?)\s*$/gm)].map((match) => match[1]!);
    if (headings.length === 0) add(`${entry.file} has no section (${SECTIONS.join(', ')})`);
    for (const heading of headings) {
      if (!(SECTIONS as readonly string[]).includes(heading)) add(`${entry.file} has the section "${heading}"; only ${SECTIONS.join(', ')} are allowed`);
    }
    const known = headings.filter((heading) => (SECTIONS as readonly string[]).includes(heading));
    const ordered = [...known].sort((first, second) => SECTIONS.indexOf(first as never) - SECTIONS.indexOf(second as never));
    if (new Set(known).size !== known.length || known.join() !== ordered.join()) {
      add(`${entry.file}: its sections must appear once each, in the order ${SECTIONS.join(', ')}`);
    }
  }
  for (const tag of documentedTags(inputs.tags, inputs.release)) {
    if (!releases.has(tag)) add(`the documented release ${tag} has no entry (src/content/docs/changelog/${tag}.md)`);
  }
  const kept = [...releases.keys()].filter((name) => inRelease(frontmatterRange(releases.get(name)!.source), inputs.release))
    .sort(compareVersions).reverse();
  if (inputs.changelogPage === undefined) {
    add('the changelog page /changelog/ is not built');
  } else {
    const listed = [...inputs.changelogPage.matchAll(/data-release="([^"]+)"/g)].map((match) => match[1]!);
    if (listed.join() !== kept.join()) add(`the changelog page lists [${listed.join(', ')}], but the build's release has [${kept.join(', ')}]`);
  }
  for (const name of kept) {
    if (!inputs.builtRoutes.has(`/changelog/${name}/`)) add(`the entry ${name} is not built at /changelog/${name}/`);
  }
  for (const route of inputs.builtRoutes) {
    const name = /^\/changelog\/(v[^/]+)\/$/.exec(route)?.[1];
    if (name !== undefined && !kept.includes(name)) add(`the build has ${route}, which is outside its release`);
  }
  return problems;
}

function contractVersion(text: string): string {
  const info = (parse(text) as { info?: { version?: unknown } }).info;
  return typeof info?.version === 'string' ? info.version : '';
}

function builtRoutes(dist: string): Set<string> {
  const walk = (directory: string): string[] => readdirSync(directory, { withFileTypes: true }).flatMap((entry) => {
    const full = path.join(directory, entry.name);
    return entry.isDirectory() ? walk(full) : entry.name === 'index.html' ? [full] : [];
  });
  return new Set(walk(dist).map((file) => `/${path.relative(dist, path.dirname(file)).split(path.sep).join('/')}/`.replace(/^\/\/$/, '/')));
}

export function main(argv: string[] = process.argv.slice(2)): number {
  const { values } = parseArgs({ args: argv, options: { dist: { type: 'string', default: path.join(SITE_ROOT, 'dist') } } });
  const dist = path.resolve(values.dist);
  const release = builtTag(dist);
  const entries = readdirSync(CHANGELOG_DIRECTORY).filter((file) => /\.mdx?$/.test(file) && !/^index\.mdx?$/.test(file))
    .map((file) => ({ file, source: readFileSync(path.join(CHANGELOG_DIRECTORY, file), 'utf8') }));
  const tags = execFileSync('git', ['tag', '--list', 'v*'], { cwd: REPO_ROOT, encoding: 'utf8' }).split('\n').filter((tag) => TAG.test(tag));
  // Check-only reads of the contract at each documented tag (only its info.version is used).
  const named = new Set([...documentedTags(tags, release), ...entries.map((entry) => entry.file.replace(/\.mdx?$/, ''))]);
  const contractVersions = Object.fromEntries(tags.filter((tag) => named.has(tag)).map((tag) => [tag,
    contractVersion(execFileSync('git', ['show', `${tag}:docs/openapi.yaml`], { cwd: REPO_ROOT, encoding: 'utf8' }))]));
  const current = contractVersion(readFileSync(path.join(REPO_ROOT, 'docs', 'openapi.yaml'), 'utf8'));
  const page = readRegularFile(path.join(dist, 'changelog', 'index.html'));
  const problems = check({ entries, tags, release, contractVersions, current,
    changelogPage: page === null ? undefined : page.toString('utf8'), builtRoutes: builtRoutes(dist) });
  console.log(`changelog: ${entries.length} entries, ${documentedTags(tags, release).length} documented tags up to ${release ?? 'the newest tag'}`);
  return report('changelog', problems);
}

if (import.meta.main) {
  process.exitCode = main();
}
