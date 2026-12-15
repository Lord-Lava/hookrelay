// The changelog check (docs/DEVELOPER_DOCS_PLAN.md Sections 5.8 and 6.1, step DD.4; D-DD24).
//
// Usage (from docs-site/, after the build): node scripts/check-changelog.ts [--dist DIR]
//
// Every documented release tag has an entry: in a release build, each tag vX.Y.Z of the repository
// from FIRST_DOCUMENTED (v0.3.1, D-DD24) up to the build's release needs
// src/content/docs/changelog/vX.Y.Z.md (.mdx when it uses a component). An unreleased preview
// (every pull request and push to main) only warns about a tag without its entry: the documentation
// gates must never block product work (D-DD25), and that tag's own documentation build fails instead. A release build keeps no entry of a
// release that was never tagged (an entry written for a version that the next release did not take),
// and when its docs commit is later than the tag (an erratum, Section 8.3) the release's changelog
// must not differ from the tag's: the index and every entry the build keeps are unchanged and none is
// deleted (the working tree is compared with the tag, so an uncommitted or untracked file counts); an entry of a
// later release, which the build drops, may exist. Each entry's frontmatter names its release (`release`,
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
/** The same directory as a repository path (git's paths). */
export const CHANGELOG_REPO_PATH = 'docs-site/src/content/docs/changelog';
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
  /** In a release build from a later docs commit: the changelog files that differ from the tag's. */
  erratumChangelogChanges?: string[];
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

/** The documented tags without an entry. */
export function missingEntries(inputs: ChangelogInputs): string[] {
  const names = new Set(inputs.entries.map((entry) => entry.file.replace(/\.mdx?$/, '')));
  return documentedTags(inputs.tags, inputs.release).filter((tag) => !names.has(tag));
}

/**
 * Whether a changelog file that an erratum's docs commit changed since the tag changes the release's
 * own changelog: the index page, an entry deleted since the tag, or an entry that the release's build
 * keeps. An entry of a later release (written on main before its tag) is dropped from the build and
 * does not count (DD.4 re-review N1).
 */
export function changesReleaseChangelog(file: string, inputs: Pick<ChangelogInputs, 'entries' | 'release'>): boolean {
  const name = path.posix.relative(CHANGELOG_REPO_PATH, file);
  // A file in a subdirectory (or outside the directory) is never one of the entries.
  if (name.includes('/') || !/\.mdx?$/.test(name) || /^index\.mdx?$/.test(name)) return true;
  const entry = inputs.entries.find((candidate) => candidate.file === name);
  return entry === undefined || inRelease(frontmatterRange(entry.source), inputs.release);
}

/**
 * The changelog files that differ between the release tag and the working tree: committed and
 * uncommitted changes (renames listed under both names) and untracked files.
 */
export function erratumChangelogFiles(release: string, git: (...args: string[]) => string): string[] {
  const lines = (text: string) => text.split('\n').map((line) => line.trim()).filter(Boolean);
  return [...new Set([
    ...lines(git('diff', '--name-only', '--no-renames', release, '--', CHANGELOG_REPO_PATH)),
    ...lines(git('ls-files', '--others', '--exclude-standard', '--', CHANGELOG_REPO_PATH)),
  ])].sort();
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
  // A preview only warns (missingEntries); a release build fails.
  if (inputs.release !== null) {
    for (const tag of missingEntries(inputs)) add(`the documented release ${tag} has no entry (src/content/docs/changelog/${tag}.md or .mdx)`);
    for (const file of (inputs.erratumChangelogChanges ?? []).filter((changed) => changesReleaseChangelog(changed, inputs))) {
      add(`an erratum never changes the changelog, but the docs commit changed ${file} since ${inputs.release}`);
    }
  }
  const kept = [...releases.keys()].filter((name) => inRelease(frontmatterRange(releases.get(name)!.source), inputs.release))
    .sort(compareVersions).reverse();
  if (inputs.release !== null) {
    for (const name of kept.filter((name) => name !== inputs.release && !inputs.tags.includes(name))) {
      add(`the build of ${inputs.release} keeps the entry ${name}, which is no release tag`);
    }
  }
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
  const git = (...args: string[]) => execFileSync('git', args, { cwd: REPO_ROOT, encoding: 'utf8' }).trim();
  // An erratum: a release build from a docs commit later than the tag (Section 8.3).
  const erratumChangelogChanges = release !== null && git('rev-parse', `${release}^{commit}`) !== git('rev-parse', 'HEAD^{commit}')
    ? erratumChangelogFiles(release, (...args) => execFileSync('git', args, { cwd: REPO_ROOT, encoding: 'utf8' })) : [];
  const inputs = { entries, tags, release, contractVersions, current,
    changelogPage: page === null ? undefined : page.toString('utf8'), builtRoutes: builtRoutes(dist), erratumChangelogChanges };
  const problems = check(inputs);
  if (release === null) {
    for (const tag of missingEntries(inputs)) {
      console.warn(`changelog: warning: the release ${tag} has no entry (src/content/docs/changelog/${tag}.md or .mdx); its documentation build fails until the next release adds it`);
    }
  }
  console.log(`changelog: ${entries.length} entries, ${documentedTags(tags, release).length} documented tags up to ${release ?? 'the newest tag'}`);
  return report('changelog', problems);
}

if (import.meta.main) {
  process.exitCode = main();
}
