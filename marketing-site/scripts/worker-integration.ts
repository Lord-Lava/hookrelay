// The waitlist Worker's integration suite on workerd (MW.4: criteria 3, 4 and 6; plan 12.5's
// marketing-worker-integration job), run offline by scripts/worker-integration-in-container.sh:
//   1. migrations from empty with wrangler d1 migrations apply --local, compared with the reviewed
//      schema snapshot (criterion 3);
//   2. the bundle Wrangler builds: no npm module, at most 50 KB (SEC-12);
//   3. wrangler dev --local serving the built site and the API: headers and CSP per route, no
//      cookie, the route table, guards, the byte-identical answer (SEC-9) and the rate-limit binding;
//   4. the capture round trip, submit to erase (criterion 4), with tools/waitlist-preview-roundtrip.ts;
//   5. the maintainer's tools (status, send, export) and the cron;
//   6. the restore procedure around a stand-in for Time Travel (criterion 6, PRIV-9);
// and for MW.5: the maintainer's preview migration commands (configurations rendered by
// scripts/wrangler-config.ts, --local in place of --remote) and the D1 verification tool on D1 itself.
// It generates fresh random keys in a private temporary directory of its own, which it removes when it
// finishes (not when it is killed), never prints a key, a token or an address,
// and exits non-zero on any failure.
import { execFileSync, spawn, type ChildProcess } from 'node:child_process';
import { cpSync, existsSync, mkdirSync, mkdtempSync, openSync, readFileSync, readdirSync, rmSync, statSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import path from 'node:path';
import { gzipSync } from 'node:zlib';
import { dumpRows, dumpSchema } from '../worker/test/schema.ts';
import { randomBytes, toBase64Url, toHex } from '../worker/src/crypto.ts';

const SITE = path.resolve(import.meta.dirname, '..');
const WRANGLER = path.join(SITE, 'deploy', 'node_modules', '.bin', 'wrangler');
/** Created here with an unpredictable name and mode 0700, so nobody else can place or read a file in it. */
const WORK = mkdtempSync(path.join(tmpdir(), 'worker-integration-'));
const PORT = 8787;
const ORIGIN = `http://127.0.0.1:${PORT}`;
const STATE = path.join(WORK, 'state');
const CONFIG = path.join(WORK, 'wrangler.json');
const KEYS = path.join(WORK, 'keys.json');
const DATABASE = 'waitlist-local';

let failures = 0;
function check(name: string, ok: boolean, detail = ''): boolean {
  console.log(JSON.stringify({ check: name, result: ok ? 'PASS' : 'FAIL', ...(ok || detail === '' ? {} : { detail }) }));
  if (!ok) failures += 1;
  return ok;
}

function wrangler(args: string[]): string {
  return execFileSync(WRANGLER, args, {
    cwd: WORK, encoding: 'utf8', maxBuffer: 64 * 1024 * 1024, stdio: ['ignore', 'pipe', 'pipe'],
    env: { ...process.env, CI: '1', WRANGLER_SEND_METRICS: 'false', HOME: WORK, XDG_CONFIG_HOME: path.join(WORK, '.config') },
  });
}

function d1(sql: string): Record<string, unknown>[] {
  const output = wrangler(['d1', 'execute', DATABASE, '--local', '--persist-to', STATE, '--config', CONFIG, '--json', '--command', sql]);
  return (JSON.parse(output.slice(output.indexOf('['))) as { results: Record<string, unknown>[] }[])[0]!.results;
}

function writeSecrets(maintenance: boolean, secrets: Record<string, string>): void {
  const lines = Object.entries({ ...secrets, MAINTENANCE_MODE: maintenance ? 'on' : 'off' }).map(([name, value]) => `${name}='${value}'`);
  writeFileSync(path.join(WORK, '.dev.vars'), `${lines.join('\n')}\n`, { mode: 0o600 });
}

let dev: ChildProcess | null = null;

async function startDev(): Promise<void> {
  const log = openSync(path.join(WORK, 'dev.log'), 'a');
  dev = spawn(WRANGLER, ['dev', '--local', '--ip', '127.0.0.1', '--port', String(PORT), '--persist-to', STATE, '--config', CONFIG, '--test-scheduled', '--show-interactive-dev-session=false'], {
    cwd: WORK, stdio: ['ignore', log, log],
    env: { ...process.env, CI: '1', WRANGLER_SEND_METRICS: 'false', HOME: WORK, XDG_CONFIG_HOME: path.join(WORK, '.config') },
  });
  for (let attempt = 0; attempt < 120; attempt += 1) {
    try {
      const response = await fetch(`${ORIGIN}/api/v1/health`);
      if (response.status === 200 || response.status === 503) return;
    } catch {
      // not listening yet
    }
    await new Promise((resolve) => setTimeout(resolve, 500));
  }
  throw new Error('wrangler dev did not start');
}

async function stopDev(): Promise<void> {
  if (dev === null) return;
  const child = dev;
  dev = null;
  const exited = new Promise((resolve) => child.once('exit', resolve));
  child.kill('SIGTERM');
  await Promise.race([exited, new Promise((resolve) => setTimeout(resolve, 10_000))]);
  if (child.exitCode === null) child.kill('SIGKILL');
  await new Promise((resolve) => setTimeout(resolve, 500));
}

function tool(name: string, args: string[], input?: string): { status: number; out: string[] } {
  try {
    const stdout = execFileSync(process.execPath, [path.join(SITE, 'tools', name), '--keys', KEYS, '--config', CONFIG, '--persist-to', STATE, ...args], {
      cwd: WORK, encoding: 'utf8', input, stdio: ['pipe', 'pipe', 'pipe'],
      env: { ...process.env, CI: '1', WRANGLER_SEND_METRICS: 'false', HOME: WORK, XDG_CONFIG_HOME: path.join(WORK, '.config') },
    });
    return { status: 0, out: stdout.trim().split('\n').filter(Boolean) };
  } catch (error) {
    const failed = error as { status?: number; stdout?: string };
    return { status: failed.status ?? 1, out: String(failed.stdout ?? '').trim().split('\n').filter(Boolean) };
  }
}

const json = (body: unknown, headers: Record<string, string> = {}) => ({
  method: 'POST', redirect: 'manual' as const, body: JSON.stringify(body),
  headers: { 'Content-Type': 'application/json', Origin: ORIGIN, 'Sec-Fetch-Site': 'same-origin', ...headers },
});
const submission = (email: string) => ({ email, challengeToken: `stub-pass-${toHex(randomBytes(8))}`, noticeVersion: 'n0-placeholder', formVersion: 'f1' });
const submit = (email: string) => fetch(`${ORIGIN}/api/v1/waitlist`, json(submission(email), { 'Idempotency-Key': crypto.randomUUID() }));

const TURNSTILE = 'https://challenges.cloudflare.com';

/** The source list of every directive of a Content-Security-Policy, by directive name. */
function directives(policy: string): Map<string, string> {
  return new Map(policy.split(';').map((directive) => directive.trim().split(/\s+/)).map(([name, ...sources]) => [name ?? '', sources.join(' ')]));
}

/** Every source of the policy that is neither a quoted keyword nor data:, so every host, once each. */
function externalSources(policy: string): string {
  const sources = [...directives(policy).values()].flatMap((list) => list.split(' ')).filter((source) => source !== '' && source !== 'data:' && !/^'[^']*'$/.test(source));
  return [...new Set(sources)].join(' ');
}

async function snapshot(response: Response): Promise<string> {
  const headers = [...response.headers.entries()].filter(([name]) => !['date', 'cf-ray', 'cf-cache-status'].includes(name)).map(([name, value]) => `${name}: ${value}`).sort();
  return `${response.status}\n${headers.join('\n')}\n\n${await response.text()}`;
}

/** The mail captured for one address, decrypted with the integration's own capture key. */
async function mailFor(address: string, captureKey: string): Promise<{ confirm: string | null; manage: string; oneClick: string }[]> {
  const { aesKey, decrypt, fromBase64Url } = await import('../worker/src/crypto.ts');
  const { bytes } = await import('../worker/src/sql.ts');
  const key = await aesKey(fromBase64Url(captureKey)!);
  const out: { confirm: string | null; manage: string; oneClick: string }[] = [];
  for (const row of d1("SELECT id, hex(body_ciphertext) AS body FROM captured_mail ORDER BY captured_at")) {
    const body = JSON.parse(new TextDecoder().decode(await decrypt(key, bytes(Uint8Array.from(String(row.body).match(/../g)!, (pair) => Number.parseInt(pair, 16)))!, `captured_mail.body|${String(row.id)}`))) as { to: string; text: string; headers: Record<string, string> };
    if (body.to !== address) continue;
    out.push({
      confirm: /\/confirm\/#token=([A-Za-z0-9_-]{43})/.exec(body.text)?.[1] ?? null,
      manage: /\/manage\/#token=(m1\.[A-Za-z0-9._-]+)/.exec(body.text)![1]!,
      oneClick: /(\/api\/v1\/waitlist\/unsubscribe\/u1\.[A-Za-z0-9._-]+)>/.exec(body.headers['List-Unsubscribe']!)![1]!,
    });
  }
  return out;
}

async function waitForMail(address: string, captureKey: string, count = 1): Promise<{ confirm: string | null; manage: string; oneClick: string }[]> {
  for (let attempt = 0; attempt < 40; attempt += 1) {
    const mails = await mailFor(address, captureKey);
    if (mails.length >= count) return mails;
    await new Promise((resolve) => setTimeout(resolve, 500));
  }
  throw new Error('no mail captured');
}

const oneClick = (pathname: string) => fetch(`${ORIGIN}${pathname}`, { method: 'POST', body: 'List-Unsubscribe=One-Click', headers: { 'Content-Type': 'application/x-www-form-urlencoded' } });

async function main(): Promise<void> {
  if (!existsSync(path.join(SITE, 'dist', '_headers'))) throw new Error('build the site first (npm run build)');
  if (!existsSync(WRANGLER)) throw new Error('install marketing-site/deploy first (npm ci --ignore-scripts)');

  // Fresh keys (dev- prefix, local only), in the work directory only.
  const captureKey = toBase64Url(randomBytes(32));
  const ring = (key = toBase64Url(randomBytes(32))) => JSON.stringify({ 'dev-1': key });
  const secrets: Record<string, string> = {
    EMAIL_HASH_KEYS: ring(), EMAIL_ENC_KEYS: ring(), MANAGE_LINK_KEYS: ring(), CAPTURE_KEYS: ring(captureKey), RATE_BUCKET_KEY: toBase64Url(randomBytes(32)),
  };
  writeFileSync(KEYS, JSON.stringify(secrets), { mode: 0o600 });
  writeSecrets(false, secrets);
  const local = JSON.parse(readFileSync(path.join(SITE, 'worker', 'wrangler.local.json'), 'utf8')) as Record<string, unknown> & {
    assets: Record<string, unknown>; d1_databases: Record<string, unknown>[];
  };
  const config = {
    ...local,
    main: path.join(SITE, 'worker', 'src', 'index.ts'),
    assets: { ...local.assets, directory: path.join(SITE, 'dist'), run_worker_first: ['/api/*', '/__scheduled'] },
    d1_databases: [{ ...local.d1_databases[0], migrations_dir: path.join(SITE, 'worker', 'migrations') }],
  };
  writeFileSync(CONFIG, JSON.stringify(config, null, 2));

  // 1. Migrations from empty and the snapshot.
  wrangler(['d1', 'migrations', 'apply', DATABASE, '--local', '--persist-to', STATE, '--config', CONFIG]);
  const schema = dumpRows(d1('SELECT type, name, sql FROM sqlite_master') as { type: unknown; name: unknown; sql: unknown }[]);
  check('givenMigrationsFromEmpty_whenAppliedByWrangler_thenSchemaMatchesSnapshot', schema === readFileSync(path.join(SITE, 'worker', 'schema.snapshot.sql'), 'utf8'));
  wrangler(['d1', 'execute', DATABASE, '--local', '--persist-to', STATE, '--config', CONFIG, '--file', path.join(SITE, 'worker', 'migrations-preview', '0001_captured_mail.sql')]);

  // 1b. The maintainer's preview migration commands (MW.5; the maintainer runs them with --remote), --local in
  // place of --remote on an empty database: worker/migrations/ then worker/migrations-preview/, each with
  // its own migrations table, from configurations rendered by scripts/wrangler-config.ts.
  const previewState = path.join(WORK, 'state-preview');
  const rendered = (purpose: string) => {
    const file = path.join(WORK, `wrangler.${purpose}.json`);
    execFileSync(process.execPath, [path.join(SITE, 'scripts', 'wrangler-config.ts'), '--environment', 'preview', '--purpose', purpose, '--out', file,
      '--site-origin', 'https://marketing-preview.integration.workers.dev', '--database-id', '0f1e2d3c-4b5a-4968-8776-655443322110'], { cwd: SITE, stdio: ['ignore', 'ignore', 'pipe'] });
    return file;
  };
  const previewD1 = (config: string, sql: string) => {
    const output = wrangler(['d1', 'execute', 'waitlist-preview', '--local', '--persist-to', previewState, '--config', config, '--json', '--command', sql]);
    return (JSON.parse(output.slice(output.indexOf('['))) as { results: Record<string, unknown>[] }[])[0]!.results;
  };
  const migrationsConfig = rendered('migrations');
  const sinkConfig = rendered('migrations-preview');
  for (const config of [migrationsConfig, sinkConfig]) wrangler(['d1', 'migrations', 'apply', 'waitlist-preview', '--local', '--persist-to', previewState, '--config', config]);
  const previewSchema = dumpRows(previewD1(migrationsConfig, 'SELECT type, name, sql FROM sqlite_master') as { type: unknown; name: unknown; sql: unknown }[]);
  check('givenPreviewMigrationCommands_whenAppliedInOrderToAnEmptyDatabase_thenTheSchemaAndTheCaptureSink', previewSchema === dumpSchema({ preview: true }));
  check('givenPreviewMigrationCommands_whenApplied_thenSchemaVersionTwoCompatibleFromLevelOne',
    JSON.stringify(previewD1(migrationsConfig, 'SELECT version, min_code_level FROM schema_version')) === '[{"version":2,"min_code_level":1}]');
  const recorded = [...previewD1(migrationsConfig, 'SELECT name FROM d1_migrations ORDER BY id'), ...previewD1(migrationsConfig, 'SELECT name FROM d1_migrations_preview ORDER BY id')].map((row) => row.name);
  check('givenPreviewMigrationCommands_whenApplied_thenEachDirectoryRecordedInItsOwnTable',
    JSON.stringify(recorded) === JSON.stringify(['0001_waitlist.sql', '0002_schema_compatibility_and_restore_lock.sql', '0001_captured_mail.sql']), JSON.stringify(recorded));
  for (const config of [migrationsConfig, sinkConfig]) wrangler(['d1', 'migrations', 'apply', 'waitlist-preview', '--local', '--persist-to', previewState, '--config', config]);
  check('givenPreviewMigrationCommands_whenAppliedAgain_thenNothingChanges', dumpRows(previewD1(migrationsConfig, 'SELECT type, name, sql FROM sqlite_master') as { type: unknown; name: unknown; sql: unknown }[]) === previewSchema);

  // 1c. The D1 verification tool (decision row 333's VERIFY items) on D1 itself, locally.
  let verify: string[];
  let verifyStatus = 0;
  try {
    verify = execFileSync(process.execPath, [path.join(SITE, 'tools', 'waitlist-d1-verify.ts'), '--config', CONFIG, '--persist-to', STATE], {
      cwd: WORK, encoding: 'utf8', stdio: ['ignore', 'pipe', 'pipe'], env: { ...process.env, CI: '1', WRANGLER_SEND_METRICS: 'false', HOME: WORK, XDG_CONFIG_HOME: path.join(WORK, '.config') },
    }).trim().split('\n');
  } catch (error) {
    verifyStatus = (error as { status?: number }).status ?? 1;
    verify = String((error as { stdout?: string }).stdout ?? '').trim().split('\n');
  }
  for (const line of verify) console.log(line);
  check('givenLocalD1_whenTheVerificationToolRuns_thenAtomicCommandsAndPerWriteChanges', verifyStatus === 0 && verify.length === 4 && verify.every((line) => line.includes('"result":"PASS"')));
  check('givenVerificationTool_whenFinished_thenNoScratchTableLeft', JSON.stringify(d1("SELECT count(*) AS n FROM sqlite_master WHERE name = 'verify_probe'")) === '[{"n":0}]');

  // 2. The bundle.
  const bundle = path.join(WORK, 'bundle');
  wrangler(['deploy', '--dry-run', '--outdir', bundle, '--minify', '--config', CONFIG]);
  const scripts = readdirSync(bundle).filter((name) => name.endsWith('.js'));
  const size = scripts.reduce((total, name) => total + statSync(path.join(bundle, name)).size, 0);
  const text = scripts.map((name) => readFileSync(path.join(bundle, name), 'utf8')).join('\n');
  // At most 50 KB as Cloudflare counts a Worker's size, compressed (decision row 334).
  check('givenWorkerBundle_whenBuilt_thenNoNpmModuleAndUnder50KB', gzipSync(text).length <= 50 * 1024 && !text.includes('node_modules'), `bytes=${size} gzip=${gzipSync(text).length}`);
  console.log(JSON.stringify({ bundleBytes: size, bundleGzipBytes: gzipSync(text).length }));

  // 3. The Worker on workerd.
  await startDev();
  const health = await fetch(`${ORIGIN}/api/v1/health`);
  check('givenCurrentSchema_whenHealthChecked_thenOk', health.status === 200 && JSON.stringify(await health.json()) === '{"status":"ok","schemaCurrent":true,"maintenance":false}');
  const pages = ['/', '/early-access/', '/confirm/', '/manage/', '/waitlist/check-email/', '/how-it-works/'];
  for (const page of pages) {
    const response = await fetch(`${ORIGIN}${page}`, { redirect: 'manual' });
    const csp = response.headers.get('content-security-policy') ?? '';
    const form = page === '/early-access/';
    check(`givenStaticRoute_whenServedByWorkersAssets_thenOnePolicyAndTurnstileOnlyOnTheFormRoute (${page})`,
      response.status === 200 && !csp.includes(',') && directives(csp).get('default-src') === "'none'" && externalSources(csp) === (form ? TURNSTILE : '')
        && directives(csp).get('frame-src') === (form ? TURNSTILE : "'none'") && response.headers.get('x-robots-tag') === 'noindex, nofollow'
        && response.headers.get('set-cookie') === null, csp);
    await response.arrayBuffer();
  }
  const notFound = await fetch(`${ORIGIN}/api/v1/nothing`, json({}));
  check('givenUnknownApiPath_whenRequested_thenNotFoundProblem', notFound.status === 404 && notFound.headers.get('content-type') === 'application/problem+json');
  const wrongMethod = await fetch(`${ORIGIN}/api/v1/waitlist`);
  check('givenKnownPathWithAnotherMethod_whenRequested_thenMethodNotAllowedWithAllow', wrongMethod.status === 405 && wrongMethod.headers.get('allow') === 'POST');
  const noOrigin = await fetch(`${ORIGIN}/api/v1/waitlist`, { method: 'POST', body: '{}', headers: { 'Content-Type': 'application/json' } });
  check('givenMissingOrigin_whenPostingJson_thenForbidden', noOrigin.status === 403);
  const form = await fetch(`${ORIGIN}/api/v1/waitlist`, { method: 'POST', body: 'a=1', headers: { 'Content-Type': 'application/x-www-form-urlencoded', Origin: ORIGIN } });
  check('givenFormEncodedBodyOnJsonRoute_whenPosting_thenUnsupportedMediaType', form.status === 415);
  const large = await fetch(`${ORIGIN}/api/v1/waitlist`, json({ email: 'x'.repeat(5000) }, { 'Idempotency-Key': crypto.randomUUID() }));
  check('givenBodyOver4KiB_whenSubmitting_thenPayloadTooLarge', large.status === 413);

  // SEC-9 on workerd: new, pending, confirmed and unsubscribed answer the same bytes.
  const address = `state-${toHex(randomBytes(4))}@integration.test`;
  const answers = [await snapshot(await submit(address)), await snapshot(await submit(address))];
  const [first] = await waitForMail(address, captureKey);
  const confirmed = await fetch(`${ORIGIN}/api/v1/waitlist/confirmations`, json({ token: first!.confirm }));
  check('givenLiveToken_whenConfirmedOnWorkerd_thenConfirmed', confirmed.status === 200);
  answers.push(await snapshot(await submit(address)));
  check('givenOneClickPost_whenListUnsubscribeBody_thenUnsubscribedWithoutOriginHeader', (await oneClick(first!.oneClick)).status === 200);
  answers.push(await snapshot(await submit(address)));
  check('givenNewPendingConfirmedUnsubscribed_whenSubmittingOnWorkerd_thenByteIdenticalResponses', new Set(answers).size === 1 && answers[0]!.startsWith('202\n'));
  check('givenAnyApiResponse_whenServed_thenNoSetCookie', !answers[0]!.toLowerCase().includes('set-cookie'));

  // 4. The capture round trip (criterion 4).
  const roundTrip = tool('waitlist-preview-roundtrip.ts', ['--origin', ORIGIN]);
  for (const line of roundTrip.out) console.log(line);
  check('givenCaptureTransport_whenRoundTripRuns_thenSubmitConfirmFollowUpUnsubscribeEraseAllPass', roundTrip.status === 0 && roundTrip.out.at(-1) === '{"roundTrip":"PASS"}');

  // 5. Tools and the cron: a beta_update to every confirmed entry, sent by the cron.
  const partner = `tools-${toHex(randomBytes(4))}@integration.test`;
  await submit(partner);
  const [partnerMail] = await waitForMail(partner, captureKey);
  await fetch(`${ORIGIN}/api/v1/waitlist/confirmations`, json({ token: partnerMail!.confirm }));
  const status = tool('waitlist-status.ts', []);
  check('givenStatusTool_whenRun_thenCountsOnly', status.status === 0 && /"entry_confirmed":1\b/.test(status.out[0] ?? '') && !(status.out[0] ?? '').includes('@'), status.out[0] ?? '');
  const queued = tool('waitlist-send.ts', ['--template', 'beta-update-t0-placeholder']);
  check('givenSendTool_whenRun_thenOneUpdateQueuedPerConfirmedEntry', queued.status === 0 && queued.out[0] === '{"queued":1}', queued.out[0] ?? '');
  const cron = await fetch(`${ORIGIN}/__scheduled?cron=${encodeURIComponent('* * * * *')}`);
  await cron.arrayBuffer();
  check('givenMinuteCron_whenTriggered_thenUpdateSent', (await waitForMail(partner, captureKey, 2)).length === 2);
  mkdirSync(path.join(WORK, 'out'));
  const exported = tool('waitlist-export.ts', ['--out', path.join(WORK, 'out', 'leads.csv')]);
  const csv = existsSync(path.join(WORK, 'out', 'leads.csv')) ? readFileSync(path.join(WORK, 'out', 'leads.csv'), 'utf8').trim().split('\r\n') : [];
  check('givenExportTool_whenRun_thenOneRowPerConfirmedEntryAndCountsPrinted', exported.status === 0 && exported.out[0] === '{"exported":1}' && csv.length === 2 && csv[1]!.includes(partner));
  const inside = tool('waitlist-export.ts', ['--out', path.join(SITE, 'build', 'leads.csv')]);
  check('givenExportPathInsideWorkTree_whenExporting_thenRefused', inside.status === 1 && !existsSync(path.join(SITE, 'build', 'leads.csv')));

  // 6. The restore procedure (criterion 6): entries before the point, withdrawals after it.
  const stays = `restore-a-${toHex(randomBytes(4))}@integration.test`;
  const erased = `restore-b-${toHex(randomBytes(4))}@integration.test`;
  for (const email of [stays, erased]) {
    await submit(email);
    const [mail] = await waitForMail(email, captureKey);
    await fetch(`${ORIGIN}/api/v1/waitlist/confirmations`, json({ token: mail!.confirm }));
  }
  // The maintainer's drill data (tools/waitlist-restore-drill.ts, MW.5 criterion 3) beside it.
  const drillState = path.join(WORK, 'out', 'drill-state.json');
  const seeded = tool('waitlist-restore-drill.ts', ['seed', '--origin', ORIGIN, '--state', drillState]);
  check('givenRestoreDrill_whenSeeded_thenTwoConfirmedTestEntries', seeded.status === 0 && /"seeded":2/.test(seeded.out.at(-1) ?? ''), seeded.out.at(-1) ?? '');
  await stopDev();
  cpSync(STATE, `${STATE}-point`, { recursive: true });
  const point = new Date(Date.now() - 1000).toISOString();
  await new Promise((resolve) => setTimeout(resolve, 1500));
  await startDev();
  const staysMail = (await mailFor(stays, captureKey))[0]!;
  const erasedMail = (await mailFor(erased, captureKey))[0]!;
  check('givenAfterRestorePoint_whenUnsubscribed_thenOk', (await oneClick(staysMail.oneClick)).status === 200);
  check('givenAfterRestorePoint_whenErased_thenOk', (await fetch(`${ORIGIN}/api/v1/waitlist/erasure`, json({ manageToken: erasedMail.manage }))).status === 200);
  const withdrawn = tool('waitlist-restore-drill.ts', ['withdraw', '--origin', ORIGIN, '--state', drillState]);
  check('givenRestoreDrill_whenWithdrawnAfterThePoint_thenUnsubscribedAndErased', withdrawn.status === 0 && /"withdrawn":2/.test(withdrawn.out.at(-1) ?? ''), withdrawn.out.at(-1) ?? '');
  await stopDev();
  writeSecrets(true, secrets);
  await startDev();
  const maintenance = await fetch(`${ORIGIN}/api/v1/health`);
  check('givenMaintenanceMode_whenHealthChecked_thenServiceUnavailable', maintenance.status === 503 && (await maintenance.json() as { maintenance: boolean }).maintenance);
  check('givenMaintenanceMode_whenSubmittingOnWorkerd_thenServiceUnavailable', (await submit(`m-${toHex(randomBytes(3))}@integration.test`)).status === 503);
  const exportFile = path.join(WORK, 'out', 'restore-export.json');
  const step1 = tool('waitlist-restore.ts', ['export', '--origin', ORIGIN, '--out', exportFile]);
  check('givenMaintenanceMode_whenRestoreExportRuns_thenHashOnlyExportWritten', step1.status === 0 && existsSync(exportFile) && !readFileSync(exportFile, 'utf8').includes('@'), step1.out[0] ?? '');
  await stopDev();
  rmSync(STATE, { recursive: true, force: true });
  cpSync(`${STATE}-point`, STATE, { recursive: true });
  await startDev();
  const restored = tool('waitlist-restore-drill.ts', ['verify', '--state', drillState, '--expect', 'restored']);
  check('givenTimeTravelStandIn_whenDrillVerified_thenBothDrillEntriesConfirmedAgain', restored.status === 0, restored.out.at(-1) ?? '');
  const refused = tool('waitlist-restore.ts', ['apply', '--origin', ORIGIN, '--export', exportFile, '--point', '2026-12-15T23:00:00Z']);
  check('givenRestorePointBeforeHashVersionChange_whenRestoreRequested_thenRefused', refused.status === 1);
  const applied = tool('waitlist-restore.ts', ['apply', '--origin', ORIGIN, '--export', exportFile, '--point', point]);
  console.log(applied.out[0] ?? '');
  check('givenRestore_whenApplied_thenCompleted', applied.status === 0);
  const { emailHash } = await import('../worker/src/subjects.ts');
  const { loadConfig } = await import('../worker/src/config.ts');
  const toolConfig = await loadConfig({ ...local.vars as Record<string, string>, ...secrets, DB: null } as never);
  const hashOf = async (email: string) => toHex((await emailHash(toolConfig, email)).hash).toUpperCase();
  const row = (email: string) => hashOf(email).then((hash) => d1(`SELECT status FROM waitlist_entry WHERE hex(email_hash) = '${hash}'`));
  check('givenRestoreBeforeUnsubscribe_whenLedgerReappliedOnD1_thenEntryUnsubscribed', JSON.stringify(await row(stays)) === '[{"status":"unsubscribed"}]');
  check('givenRestoreBeforeErasure_whenLedgerReappliedOnD1_thenEntryGone', JSON.stringify(await row(erased)) === '[]');
  const reconciled = tool('waitlist-restore-drill.ts', ['verify', '--state', drillState, '--expect', 'reconciled']);
  check('givenRestoreApplied_whenDrillVerified_thenItsUnsubscribeAndErasureHold', reconciled.status === 0, reconciled.out.at(-1) ?? '');
  check('givenRestoredOutboxRows_whenRestoreCompletesOnD1_thenNoneSendable', JSON.stringify(d1("SELECT count(*) AS n FROM email_outbox WHERE status IN ('pending', 'sending')")) === '[{"n":0}]');
  const state = () => JSON.stringify(d1('SELECT id, status, manage_epoch, purge_after FROM waitlist_entry ORDER BY id'));
  const afterFirst = state();
  const again = tool('waitlist-restore.ts', ['apply', '--origin', ORIGIN, '--export', exportFile, '--point', point]);
  check('givenRestoreAppliedTwice_whenSecondApplyCompletes_thenEntriesUnchanged', again.status === 0 && state() === afterFirst);
  const elsewhere = tool('waitlist-restore.ts', ['export', '--origin', `http://localhost:${PORT}`, '--out', path.join(WORK, 'out', 'elsewhere.json')]);
  check('givenOriginOtherThanTheSite_whenRestoreToolRuns_thenRefused', elsewhere.status === 1 && !existsSync(path.join(WORK, 'out', 'elsewhere.json')));
  await stopDev();
  writeSecrets(false, secrets);
  await startDev();
  check('givenRestoreDone_whenMaintenanceCleared_thenHealthOk', (await fetch(`${ORIGIN}/api/v1/health`)).status === 200);
  check('givenRestoredUnsubscribe_whenOneClickRepeated_thenStillUnsubscribed', (await oneClick(staysMail.oneClick)).status === 200 && JSON.stringify(await row(stays)) === '[{"status":"unsubscribed"}]');

  // The rate-limit binding last (it spends this client's quota): at most 10 submissions a minute.
  let limited: Response | null = null;
  for (let index = 0; index < 12 && limited === null; index += 1) {
    const response = await submit(`burst-${index}-${toHex(randomBytes(3))}@integration.test`);
    if (response.status === 429) limited = response;
    else await response.arrayBuffer();
  }
  check('givenTenSubmissionsFromOneIpInAMinute_whenEleventh_thenRateLimitedWithRetryAfter', limited !== null && limited.headers.get('retry-after') === '60');
  await stopDev();

  // SEC-5 on workerd: the Worker's own log lines hold no address, token or path.
  const own = readFileSync(path.join(WORK, 'dev.log'), 'utf8').split('\n').filter((line) => line.includes('{"route":'));
  check('givenWorkerLogLines_whenScanned_thenNoAddressTokenOrPath', own.length > 10 && own.every((line) => !line.includes('@') && !line.includes('u1.') && !line.includes('m1.') && !line.includes('/api/')), `lines=${own.length}`);
}

try {
  await main();
} catch (error) {
  check('integration suite completed', false, error instanceof Error ? error.message.split('\n')[0]! : 'error');
  // Wrangler's own lines of the dev server, without request paths (they carry link tokens).
  const log = existsSync(path.join(WORK, 'dev.log')) ? readFileSync(path.join(WORK, 'dev.log'), 'utf8').split('\n') : [];
  for (const line of log.filter((entry) => !/\/api\/|@|u1\.|m1\.|token/.test(entry)).slice(-25)) console.log(`dev.log: ${line}`);
} finally {
  await stopDev();
  rmSync(WORK, { recursive: true, force: true, maxRetries: 3 });
}
console.log(JSON.stringify({ failures }));
process.exitCode = failures === 0 ? 0 : 1;
