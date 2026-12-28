// A rehearsal of the maintainer's tools on production, which does not exist: a copy of the site as it
// will be once production may open (its own domain, final texts, its own widget), with a stand-in for
// Wrangler in place of the real one, so `--remote` reaches a local database only. Used by
// waitlist-production.test.ts (over node:sqlite) and scripts/worker-integration.ts (over workerd's D1).
import { execFileSync, spawnSync } from 'node:child_process';
import { chmodSync, cpSync, mkdirSync, readFileSync, writeFileSync } from 'node:fs';
import path from 'node:path';
import { render } from '../tools/waitlist/lib.ts';
import { aesKey, encrypt, fromBase64Url, hmac, hmacKey, utf8 } from '../worker/src/crypto.ts';

const SITE = path.resolve(import.meta.dirname, '..');
export const PRODUCTION_ORIGIN = 'https://production-rehearsal.example';
export const PRODUCTION_ID = '11111111-2222-4333-8444-555555555555';
export const PREVIEW_ID = '0f1e2d3c-4b5a-4968-8776-655443322110';

/** The copy in `directory`; `wrangler` is the stand-in's source (a Node.js module). Returns its marketing-site. */
export function productionSite(directory: string, wrangler: string): string {
  const site = path.join(directory, 'repository', 'marketing-site');
  for (const name of ['package.json', 'src/config', 'scripts', 'tools', 'worker']) cpSync(path.join(SITE, name), path.join(site, name), { recursive: true });
  const shared = 'docs-site/scripts/lib/regular-file.ts';
  cpSync(path.join(SITE, '..', shared), path.join(site, '..', shared));
  const edit = (file: string, from: RegExp, to: string) => {
    const text = readFileSync(path.join(site, file), 'utf8');
    if (!from.test(text)) throw new Error(`${file}: nothing to replace`);
    writeFileSync(path.join(site, file), text.replace(from, to));
  };
  edit('src/config/brand.ts', /siteOrigin = '[^']+'/, `siteOrigin = '${PRODUCTION_ORIGIN}'`);
  edit('src/config/waitlist.ts', /sitekey: '[^']+'/, "sitekey: 'rehearsal-sitekey'");
  // The tools, SQLite and D1 all read the real clock here, so the copy's end moves with it: a year ahead of any day.
  const midnight = (days: number) => `"${new Date(Date.now() + days * 86_400_000).toISOString().slice(0, 10)}T00:00:00Z"`;
  edit('src/config/waitlist-end.json', /"signUpsEnd": "[^"]+"/, `"signUpsEnd": ${midnight(365)}`);
  edit('src/config/waitlist-end.json', /"deletedBy": "[^"]+"/, `"deletedBy": ${midnight(386)}`);
  // The current texts are final; one older template stays the placeholder that it was.
  edit('worker/src/legal.generated.ts', /"placeholder": true/g, '"placeholder": false');
  edit('worker/src/legal.generated.ts', /("beta-update-t0-placeholder": \{\s*"kind": "beta_update",\s*"placeholder": )false/, '$1true');
  const command = path.join(site, 'deploy', 'node_modules', '.bin', 'wrangler');
  mkdirSync(path.dirname(command), { recursive: true });
  writeFileSync(command, `#!/usr/bin/env node\n${wrangler}`);
  chmodSync(command, 0o755);
  // The copy is a work tree of its own, as the real one is.
  mkdirSync(path.join(site, '..', '.git'));
  return site;
}

/** The production configuration of `purpose`, rendered by the copy's own scripts/wrangler-config.ts. */
export function renderProduction(site: string, purpose: 'tools' | 'migrations', out: string): string {
  execFileSync(process.execPath, [path.join(site, 'scripts', 'wrangler-config.ts'), '--environment', 'production', '--purpose', purpose, '--database-id', PRODUCTION_ID,
    '--preview-database-id', PREVIEW_ID, '--out', out], { stdio: ['ignore', 'ignore', 'pipe'] });
  return out;
}

/**
 * A module for `node --import` that answers the tools' health checks of `origin` and refuses every other
 * request. WAITLIST_MAINTENANCE lists the answers in order, `on` or `off`; the last one repeats, and any other
 * word is no answer.
 */
export function healthStub(directory: string, origin = PRODUCTION_ORIGIN): string {
  const file = path.join(directory, `health-${new URL(origin).hostname}.mjs`);
  writeFileSync(file, `const answers = process.env.WAITLIST_MAINTENANCE.split(',');
globalThis.fetch = async (url) => {
  if (String(url) !== '${origin}/api/v1/health') throw new Error('unexpected request');
  const answer = answers.length > 1 ? answers.shift() : answers[0];
  if (answer !== 'on' && answer !== 'off') throw new Error('no answer');
  return Response.json({ maintenance: answer === 'on' }, { status: answer === 'on' ? 503 : 200 });
};
`);
  return file;
}

export type Keys = Record<string, string | Record<string, string>>;

/** One entry under the `prod-1` (or `version`) keys, as the Worker stores it, as SQL. */
export async function entrySql(keys: Keys, email: string, options: { version?: number; status?: 'confirmed' | 'pending' } = {}): Promise<string> {
  const { version = 1, status = 'confirmed' } = options;
  const raw = (ring: string) => fromBase64Url((keys[ring] as Record<string, string>)[`prod-${version}`]!)!;
  const id = crypto.randomUUID();
  const now = Date.now() - 60_000;
  return render(`INSERT INTO waitlist_entry (id, email_hash, email_hash_version, email_ciphertext, email_key_version, status, created_at, updated_at, confirmed_at, purge_after)
    VALUES (?1, ?2, ?3, ?4, ?3, ?5, ?6, ?6, ?7, ?8)`, [
    id, await hmac(await hmacKey(raw('EMAIL_HASH_KEYS')), `email|${email}`), version,
    await encrypt(await aesKey(raw('EMAIL_ENC_KEYS')), utf8(email), `waitlist_entry.email|${id}`), status, now, status === 'confirmed' ? now : null, now + 30 * 86_400_000,
  ]);
}

export interface ToolRun { status: number; stdout: string; stderr: string }

export interface ToolCall {
  site: string;
  tool: string;
  args: string[];
  env: Record<string, string>;
  /** Standard input: an address. */
  input?: string;
  /** What the person types at the terminal; without it the tool has no terminal. */
  typed?: string;
}

/**
 * Runs one of the copy's tools. With `typed` it runs under script(1) of util-linux, which gives it a
 * terminal of its own; what it prints there comes back in `stdout`.
 */
export function runTool({ site, tool, args, env, input = '', typed }: ToolCall): ToolRun {
  const command = [process.execPath, path.join(site, 'tools', tool), ...args];
  const options = { encoding: 'utf8' as const, env: { ...process.env, ...env } };
  const quote = (text: string) => `'${text.replace(/'/g, "'\\''")}'`;
  // Without `typed`: setsid takes the terminal of the person who runs the tests away.
  const result = typed === undefined
    ? spawnSync('setsid', ['--wait', ...command], { ...options, input })
    : spawnSync('script', ['--quiet', '--return', '--command', `printf %s ${quote(input)} | ${command.map(quote).join(' ')}`, '/dev/null'], { ...options, input: `${typed}\n` });
  return { status: result.status ?? 1, stdout: result.stdout.replace(/\r\n/g, '\n'), stderr: result.stderr };
}
