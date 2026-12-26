// The deploy artefact of the marketing site and its waitlist Worker (MW.5; plan 15 MW.5, AR 11.6 step
// 3), built by marketing-deploy.yml's build job, which holds no secret, from the built site:
//   site/                    dist/ as built (with MARKETING_SITE_ORIGIN for a preview), static files only;
//   worker/index.js          the Worker bundled by the admitted Wrangler (wrangler deploy --dry-run), no npm module, at most 50 KB gzip;
//   wrangler.preview.json    rendered from worker/wrangler.template.json (scripts/wrangler-config.ts), with
//   wrangler.production.json the ${D1_DATABASE_ID} placeholder the deploy job fills; production only when asked.
// `build` refuses server code or configuration among the static files (_worker.js, functions/,
// _routes.json, _redirects (Workers static assets follow it, also to other hosts), .assetsignore,
// wrangler.*, .npmrc, .env*, .dev.vars, node_modules) and any symbolic link, then packs a
// deterministic ustar archive and writes its SHA-256. `unpack` (the check jobs) verifies the SHA-256 and
// the layout and unpacks into an empty directory. The deploy jobs repeat the checks in their own shell
// step, so no repository code runs beside the token.
// Usage: node scripts/deploy-artefact.ts build --out DIR --preview-origin URL [--production]
//        node scripts/deploy-artefact.ts unpack --archive FILE --sha256 HEX --out DIR
import { execFileSync } from 'node:child_process';
import { cpSync, existsSync, lstatSync, mkdirSync, mkdtempSync, readdirSync, readFileSync, rmSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import path from 'node:path';
import { parseArgs } from 'node:util';
import { gzipSync } from 'node:zlib';
import { pack, readArchive, readEntries, sha256, treeEntries, unpack, type TarEntry } from '../../docs-site/scripts/lib/tar.ts';
import { loadTemplate, renderConfig, type Environment } from './wrangler-config.ts';

const SITE = path.resolve(import.meta.dirname, '..');
const WRANGLER = path.join(SITE, 'deploy', 'node_modules', '.bin', 'wrangler');
export const ARCHIVE = 'marketing-deploy.tar';
export const BUNDLE_LIMIT = 50 * 1024;

/** A static file name that is server code or configuration, refused anywhere under site/. */
const FORBIDDEN_STATIC = /(?:^|\/)(?:_worker\.js|_routes\.json|_redirects|\.assetsignore|wrangler\.[^/]*|\.npmrc|\.dev\.vars|\.env[^/]*|node_modules)(?:\/|$)|^site\/functions(?:\/|$)/;
const CONFIGS = ['wrangler.preview.json', 'wrangler.production.json'];

/** Every way the archive's entries leave the layout above (an empty list is the only success). */
export function artefactProblems(entries: readonly TarEntry[], production: boolean | null = null): string[] {
  const problems: string[] = [];
  const files = entries.filter((entry) => entry.type === 'file').map((entry) => entry.path);
  for (const entry of entries) {
    const top = entry.path.split('/')[0]!;
    if (entry.type === 'directory' && !['site', 'worker'].includes(top)) problems.push(`${entry.path}: an unexpected directory`);
    if (entry.type === 'file' && !entry.path.startsWith('site/') && entry.path !== 'worker/index.js' && !CONFIGS.includes(entry.path)) problems.push(`${entry.path}: an unexpected file`);
    if (entry.path.startsWith('site/') && FORBIDDEN_STATIC.test(entry.path)) problems.push(`${entry.path}: server code or configuration among the static files`);
    if (entry.path.startsWith('worker/') && entry.type === 'file' && entry.path !== 'worker/index.js') problems.push(`${entry.path}: the Worker is one bundle`);
  }
  for (const required of ['worker/index.js', 'wrangler.preview.json', 'site/index.html', 'site/_headers']) {
    if (!files.includes(required)) problems.push(`${required} is missing`);
  }
  if (production === true && !files.includes('wrangler.production.json')) problems.push('wrangler.production.json is missing from a production artefact');
  if (production === false && files.includes('wrangler.production.json')) problems.push('wrangler.production.json in a preview-only artefact');
  const bundle = entries.find((entry) => entry.path === 'worker/index.js')?.data;
  if (bundle !== undefined) {
    if (gzipSync(bundle).length > BUNDLE_LIMIT) problems.push(`worker/index.js is over ${BUNDLE_LIMIT} bytes gzip (SEC-12)`);
    if (bundle.includes('node_modules')) problems.push('worker/index.js holds an npm module (SEC-12)');
  }
  return problems;
}

function refuseLinks(root: string): void {
  const walk = (directory: string) => {
    for (const name of readdirSync(directory)) {
      const full = path.join(directory, name);
      const stat = lstatSync(full);
      if (stat.isSymbolicLink()) throw new Error(`deploy-artefact: ${path.relative(root, full)} is a symbolic link`);
      if (stat.isDirectory()) walk(full);
    }
  };
  walk(root);
}

/** The Worker bundle, built offline by the admitted Wrangler with no Cloudflare credential in its environment. */
function bundleWorker(work: string): Buffer {
  const local = JSON.parse(readFileSync(path.join(SITE, 'worker', 'wrangler.local.json'), 'utf8')) as Record<string, unknown> & { assets: Record<string, unknown>; d1_databases: Record<string, unknown>[] };
  const config = { ...local, main: path.join(SITE, 'worker', 'src', 'index.ts'), assets: { ...local.assets, directory: path.join(SITE, 'dist') } };
  writeFileSync(path.join(work, 'bundle.json'), JSON.stringify(config));
  const env = Object.fromEntries(Object.entries(process.env).filter(([name]) => !/^(?:CLOUDFLARE_|CF_|MARKETING_CF_)/.test(name)));
  execFileSync(WRANGLER, ['deploy', '--dry-run', '--outdir', path.join(work, 'out'), '--minify', '--config', path.join(work, 'bundle.json')], {
    cwd: work, stdio: ['ignore', 'ignore', 'inherit'], env: { ...env, CI: '1', WRANGLER_SEND_METRICS: 'false', HOME: work, XDG_CONFIG_HOME: path.join(work, '.config') },
  });
  return readFileSync(path.join(work, 'out', 'index.js'));
}

function build(out: string, previewOrigin: string, production: boolean): void {
  if (existsSync(out)) throw new Error(`deploy-artefact: ${out} exists; the artefact is built into a new directory`);
  if (!existsSync(path.join(SITE, 'dist', '_headers'))) throw new Error('deploy-artefact: build the site first (npm run build)');
  refuseLinks(path.join(SITE, 'dist'));
  const work = mkdtempSync(path.join(tmpdir(), 'marketing-artefact-'));
  try {
    const tree = path.join(work, 'tree');
    mkdirSync(path.join(tree, 'worker'), { recursive: true });
    cpSync(path.join(SITE, 'dist'), path.join(tree, 'site'), { recursive: true, verbatimSymlinks: true });
    writeFileSync(path.join(tree, 'worker', 'index.js'), bundleWorker(work));
    const environments: Environment[] = production ? ['preview', 'production'] : ['preview'];
    for (const environment of environments) {
      const { config, problems } = renderConfig(loadTemplate(), { environment, ...(environment === 'preview' ? { siteOrigin: previewOrigin } : {}) });
      if (problems.length > 0) throw new Error(`deploy-artefact: the ${environment} configuration is refused:\n  ${problems.join('\n  ')}`);
      writeFileSync(path.join(tree, `wrangler.${environment}.json`), `${JSON.stringify(config, null, 2)}\n`);
    }
    const entries = treeEntries(tree);
    const problems = artefactProblems(entries, production);
    if (problems.length > 0) throw new Error(`deploy-artefact: ${problems.join('; ')}`);
    const archive = pack(entries);
    mkdirSync(out, { recursive: true });
    writeFileSync(path.join(out, ARCHIVE), archive, { flag: 'wx' });
    writeFileSync(path.join(out, `${ARCHIVE}.sha256`), `${sha256(archive)}  ${ARCHIVE}\n`, { flag: 'wx' });
    console.log(JSON.stringify({ archive: ARCHIVE, entries: entries.length, sha256: sha256(archive), production }));
  } finally {
    rmSync(work, { recursive: true, force: true });
  }
}

/** Verifies the archive's SHA-256 and layout, then unpacks it into an empty directory. */
export function unpackArtefact(file: string, expected: string, out: string): TarEntry[] {
  if (!/^[0-9a-f]{64}$/.test(expected)) throw new Error('deploy-artefact: the expected SHA-256 is not 64 lower-case hexadecimal characters');
  const archive = readArchive(file);
  if (sha256(archive) !== expected) throw new Error('deploy-artefact: the archive does not have the SHA-256 that the build job recorded');
  const problems = artefactProblems(readEntries(archive));
  if (problems.length > 0) throw new Error(`deploy-artefact: ${problems.join('; ')}`);
  return unpack(archive, out);
}

if (import.meta.main) {
  const { values, positionals } = parseArgs({
    allowPositionals: true,
    options: { out: { type: 'string' }, 'preview-origin': { type: 'string' }, production: { type: 'boolean', default: false }, archive: { type: 'string' }, sha256: { type: 'string' } },
  });
  try {
    if (positionals[0] === 'build' && values.out !== undefined && values['preview-origin'] !== undefined) build(path.resolve(values.out), values['preview-origin'], values.production);
    else if (positionals[0] === 'unpack' && values.archive !== undefined && values.sha256 !== undefined && values.out !== undefined) {
      console.log(JSON.stringify({ unpacked: unpackArtefact(values.archive, values.sha256, path.resolve(values.out)).length }));
    } else {
      console.error('deploy-artefact: usage: build --out DIR --preview-origin URL [--production] | unpack --archive FILE --sha256 HEX --out DIR');
      process.exitCode = 2;
    }
  } catch (error) {
    console.error(error instanceof Error ? error.message : 'deploy-artefact: failed');
    process.exitCode = 1;
  }
}
