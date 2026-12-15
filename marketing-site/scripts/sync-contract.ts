// Copies the released contract inputs into contract/ (plan MW-D13, MARKETING_CONTRACT_REF): the
// claims register, the receiver contract and the documentation samples, each read with
// `git show <ref>:<path>` at the tag of contract-ref.json, never from the working tree. The site
// reads contract/ only. contract/manifest.json records the tag, its commit and every file's SHA-256,
// and the SHA-256 of each tripwire (backend sources the simulation engine ports; not copied).
//
// Usage (from marketing-site/, in a clone that has the tag; CI fetches it):
//   node scripts/sync-contract.ts           write contract/ from the tag
//   node scripts/sync-contract.ts --check   fail when contract/ differs from the tag in any byte
//   node scripts/sync-contract.ts --verify-manifest   offline: every file matches contract/manifest.json
import { execFileSync } from 'node:child_process';
import { createHash } from 'node:crypto';
import { existsSync, mkdirSync, readFileSync, readdirSync, rmSync, writeFileSync } from 'node:fs';
import path from 'node:path';
import { parseArgs } from 'node:util';

export const SITE_ROOT = path.resolve(import.meta.dirname, '..');
export const CONTRACT_DIR = path.join(SITE_ROOT, 'contract');

export interface ContractRef {
  ref: string;
  files: string[];
  /** Files recorded by hash only (no copy): the backend sources the simulation engine ports. */
  tripwires?: string[];
}

export interface Manifest {
  ref: string;
  commit: string;
  files: Record<string, { sha256: string }>;
  tripwires?: Record<string, { sha256: string }>;
}

export function sha256(content: Buffer | string): string {
  return createHash('sha256').update(content).digest('hex');
}

/** The local name of a repository file inside contract/ (its path with the directory prefix kept). */
export function localName(repositoryPath: string): string {
  return repositoryPath.replaceAll('/', '__');
}

export function loadRef(file = path.join(SITE_ROOT, 'contract-ref.json')): ContractRef {
  const parsed = JSON.parse(readFileSync(file, 'utf8')) as ContractRef;
  if (!/^v\d+\.\d+\.\d+$/.test(parsed.ref)) throw new Error(`contract-ref.json: ${parsed.ref} is not a release tag vX.Y.Z`);
  return parsed;
}

/** Problems between the manifest and the files of a contract directory (offline; used by the tests). */
export function manifestProblems(directory = CONTRACT_DIR, wanted: ContractRef = loadRef()): string[] {
  const manifestFile = path.join(directory, 'manifest.json');
  if (!existsSync(manifestFile)) return ['contract/manifest.json is missing'];
  const manifest = JSON.parse(readFileSync(manifestFile, 'utf8')) as Manifest;
  const problems: string[] = [];
  if (manifest.ref !== wanted.ref) problems.push(`manifest is for ${manifest.ref}, contract-ref.json names ${wanted.ref}`);
  const listed = Object.keys(manifest.files).sort();
  if (JSON.stringify(listed) !== JSON.stringify([...wanted.files].sort())) problems.push('manifest files differ from contract-ref.json');
  const tripwires = Object.keys(manifest.tripwires ?? {}).sort();
  if (JSON.stringify(tripwires) !== JSON.stringify([...(wanted.tripwires ?? [])].sort())) problems.push('manifest tripwires differ from contract-ref.json');
  for (const [file, entry] of Object.entries(manifest.tripwires ?? {})) {
    if (!/^[0-9a-f]{64}$/.test(entry.sha256)) problems.push(`${file}: the tripwire hash is not a SHA-256`);
  }
  for (const [file, entry] of Object.entries(manifest.files)) {
    const local = path.join(directory, localName(file));
    if (!existsSync(local)) problems.push(`${file}: missing from contract/`);
    else if (sha256(readFileSync(local)) !== entry.sha256) problems.push(`${file}: content differs from the manifest`);
  }
  const extra = readdirSync(directory).filter((name) => name !== 'manifest.json' && !wanted.files.map(localName).includes(name));
  for (const name of extra) problems.push(`contract/${name} is not listed in contract-ref.json`);
  return problems;
}

function git(args: string[]): Buffer {
  return execFileSync('git', args, { cwd: SITE_ROOT, maxBuffer: 16 * 1024 * 1024 });
}

function snapshot(wanted: ContractRef): { manifest: Manifest; contents: Map<string, Buffer> } {
  const commit = git(['rev-parse', `${wanted.ref}^{commit}`]).toString().trim();
  const contents = new Map<string, Buffer>();
  const files: Manifest['files'] = {};
  for (const file of wanted.files) {
    const content = git(['show', `${commit}:${file}`]);
    contents.set(file, content);
    files[file] = { sha256: sha256(content) };
  }
  const tripwires: Manifest['files'] = {};
  for (const file of wanted.tripwires ?? []) tripwires[file] = { sha256: sha256(git(['show', `${commit}:${file}`])) };
  const manifest: Manifest = { ref: wanted.ref, commit, files };
  if (wanted.tripwires !== undefined) manifest.tripwires = tripwires;
  return { manifest, contents };
}

function main(): number {
  const { values } = parseArgs({ options: { check: { type: 'boolean', default: false }, 'verify-manifest': { type: 'boolean', default: false } } });
  const wanted = loadRef();
  if (values['verify-manifest']) {
    const problems = manifestProblems(CONTRACT_DIR, wanted);
    if (problems.length > 0) {
      console.error(problems.join('\n'));
      return 1;
    }
    console.log(`sync-contract: contract/ matches its manifest (${wanted.ref})`);
    return 0;
  }
  const { manifest, contents } = snapshot(wanted);
  const manifestText = `${JSON.stringify(manifest, null, 2)}\n`;
  if (values.check) {
    const problems = manifestProblems(CONTRACT_DIR, wanted);
    const recorded = existsSync(path.join(CONTRACT_DIR, 'manifest.json')) ? readFileSync(path.join(CONTRACT_DIR, 'manifest.json'), 'utf8') : '';
    if (recorded !== manifestText) problems.push(`contract/manifest.json does not match ${wanted.ref} (${manifest.commit})`);
    for (const [file, content] of contents) {
      const local = path.join(CONTRACT_DIR, localName(file));
      if (!existsSync(local) || !readFileSync(local).equals(content)) problems.push(`${file}: contract/ differs from ${wanted.ref}`);
    }
    if (problems.length > 0) {
      console.error(problems.join('\n'));
      return 1;
    }
    console.log(`sync-contract: contract/ equals ${wanted.ref} (${manifest.commit})`);
    return 0;
  }
  rmSync(CONTRACT_DIR, { recursive: true, force: true });
  mkdirSync(CONTRACT_DIR);
  for (const [file, content] of contents) writeFileSync(path.join(CONTRACT_DIR, localName(file)), content);
  writeFileSync(path.join(CONTRACT_DIR, 'manifest.json'), manifestText);
  console.log(`sync-contract: wrote ${contents.size} files from ${wanted.ref} (${manifest.commit})`);
  return 0;
}

if (import.meta.main) process.exitCode = main();
