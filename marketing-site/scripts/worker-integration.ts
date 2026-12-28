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
//   7. real mail against a fake provider on loopback (MW.6): every class of answer, the hold, the
//      idempotency key, and the provider's signed events, on workerd's own fetch, streams and WebCrypto;
//   8. the maintainer's tools on production (MW.6), in a rehearsal copy whose Wrangler keeps to a local
//      database (test/production-site.ts): set-up, dry runs, typed approvals and the restore on D1;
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
import { ISO_3166_1, listedCountryRules, parseCountryRules } from '../src/config/waitlist-countries.ts';
import { listedWaitlistEnd, parseWaitlistEnd } from '../src/config/waitlist-end.ts';
import { dumpRows, dumpSchema } from '../worker/test/schema.ts';
import { randomBytes, toBase64Url, toHex } from '../worker/src/crypto.ts';
import { TEST_TIME_HEADER } from '../worker/src/end.ts';
import { CURRENT_FORM, CURRENT_NOTICE } from '../worker/src/legal.generated.ts';
import { SENDER_ADDRESS, sender } from '../worker/src/mail.ts';
import { signedEvent } from '../worker/test/provider.ts';
import { entrySql, healthStub, PREVIEW_ID, PRODUCTION_ID, PRODUCTION_ORIGIN, productionSite, renderProduction, runTool, type Keys } from '../test/production-site.ts';
import { FakeMailProvider } from './lib/fake-mail-provider.ts';

const SITE = path.resolve(import.meta.dirname, '..');
const WRANGLER = path.join(SITE, 'deploy', 'node_modules', '.bin', 'wrangler');
/** Created here with an unpredictable name and mode 0700, so nobody else can place or read a file in it. */
const WORK = mkdtempSync(path.join(tmpdir(), 'worker-integration-'));
const PORT = 8787;
const ORIGIN = `http://127.0.0.1:${PORT}`;
/**
 * A connection of its own for every request. The calls of Wrangler and of the tools block this process for
 * seconds, longer than the server keeps an idle connection: it closes one unseen, and a request that took it from the
 * pool afterwards failed now and then ("fetch failed", UND_ERR_SOCKET).
 */
const fetch = (input: string | URL, init: RequestInit = {}): Promise<Response> => {
  const headers = new Headers(init.headers);
  headers.set('Connection', 'close');
  return globalThis.fetch(input, { ...init, headers });
};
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

function d1(sql: string, state = STATE, config = CONFIG): Record<string, unknown>[] {
  const output = wrangler(['d1', 'execute', DATABASE, '--local', '--persist-to', state, '--config', config, '--json', '--command', sql]);
  return (JSON.parse(output.slice(output.indexOf('['))) as { results: Record<string, unknown>[] }[])[0]!.results;
}

function writeSecrets(maintenance: boolean, secrets: Record<string, string>): void {
  const lines = Object.entries({ ...secrets, MAINTENANCE_MODE: maintenance ? 'on' : 'off' }).map(([name, value]) => `${name}='${value}'`);
  writeFileSync(path.join(WORK, '.dev.vars'), `${lines.join('\n')}\n`, { mode: 0o600 });
}

let dev: ChildProcess | null = null;

async function startDev(state = STATE, config = CONFIG, logName = 'dev.log'): Promise<void> {
  const log = openSync(path.join(WORK, logName), 'a');
  dev = spawn(WRANGLER, ['dev', '--local', '--ip', '127.0.0.1', '--port', String(PORT), '--persist-to', state, '--config', config, '--test-scheduled', '--show-interactive-dev-session=false'], {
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
const submission = (email: string) => ({ email, challengeToken: `stub-pass-${toHex(randomBytes(8))}`, noticeVersion: CURRENT_NOTICE, formVersion: CURRENT_FORM, ageAndCountryConfirmed: true });
const submit = (email: string) => fetch(`${ORIGIN}/api/v1/waitlist`, json(submission(email), { 'Idempotency-Key': crypto.randomUUID() }));

/** As submit, but waits as asked when this client's ten submissions a minute are used up. */
async function submitPatiently(body: Record<string, unknown>, headers: Record<string, string> = {}): Promise<Response> {
  for (let attempt = 0; ; attempt += 1) {
    const response = await fetch(`${ORIGIN}/api/v1/waitlist`, json(body, { 'Idempotency-Key': crypto.randomUUID(), ...headers }));
    if (response.status !== 429 || attempt === 2) return response;
    await response.arrayBuffer();
    await new Promise((resolve) => setTimeout(resolve, (Number(response.headers.get('retry-after')) || 60) * 1000));
  }
}

/** What workerd puts into request.cf for one request: Miniflare's own header, which Cloudflare does not know. */
const reported = (country: string | null) => ({ 'MF-CF-Blob': JSON.stringify({ country }) });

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

/** 7. A Worker with the provider's transport, its own database and keys, and the fake provider beside it. */
async function realMail(local: Record<string, unknown>): Promise<void> {
  const home = path.join(WORK, 'mail');
  const state = path.join(home, 'state');
  const configFile = path.join(home, 'wrangler.json');
  mkdirSync(home);
  const providerPort = 8790;
  const apiKey = `re_test_${toHex(randomBytes(16))}`;
  const eventsKey = `whsec_${Buffer.from(randomBytes(24)).toString('base64')}`;
  const vars = Object.fromEntries(Object.entries(local.vars as Record<string, string>).filter(([name]) => name !== 'CAPTURE_KEY_ID'));
  const base = local as { ratelimits: { name: string; simple: { period: number } }[]; assets: object; d1_databases: object[] };
  writeFileSync(configFile, JSON.stringify({
    ...local, main: path.join(SITE, 'worker', 'src', 'index.ts'),
    assets: { ...base.assets, directory: path.join(SITE, 'dist'), run_worker_first: ['/api/*', '/__scheduled'] },
    d1_databases: [{ ...base.d1_databases[0], migrations_dir: path.join(SITE, 'worker', 'migrations') }],
    // More submissions than a person makes in a minute.
    ratelimits: base.ratelimits.map((limit) => (limit.name === 'RL_SUBMIT' ? { ...limit, simple: { ...limit.simple, limit: 100 } } : limit)),
    vars: { ...vars, MAIL_TRANSPORT: 'resend', RESEND_BASE_URL: `http://127.0.0.1:${providerPort}` },
  }));
  const ring = () => JSON.stringify({ 'dev-1': toBase64Url(randomBytes(32)) });
  const secrets = { EMAIL_HASH_KEYS: ring(), EMAIL_ENC_KEYS: ring(), MANAGE_LINK_KEYS: ring(), RATE_BUCKET_KEY: toBase64Url(randomBytes(32)), RESEND_API_KEY: apiKey, PROVIDER_EVENTS_KEY: eventsKey };
  writeFileSync(path.join(home, '.dev.vars'), `${Object.entries(secrets).map(([name, value]) => `${name}='${value}'`).join('\n')}\n`, { mode: 0o600 });
  wrangler(['d1', 'migrations', 'apply', DATABASE, '--local', '--persist-to', state, '--config', configFile]);
  const query = (sql: string) => d1(sql, state, configFile);

  const provider = new FakeMailProvider();
  await provider.listen(providerPort);
  try {
    await startDev(state, configFile, 'mail.log');
    const address = (name: string) => `${name}-${toHex(randomBytes(4))}@integration.test`;
    /** The outbox row of the newest submission. */
    const newest = () => query('SELECT status, attempts, last_error_code, provider_message_id, params_ciphertext IS NULL AS wiped FROM email_outbox ORDER BY created_at DESC, rowid DESC LIMIT 1')[0]!;
    const settled = async (accept: (row: Record<string, unknown>) => boolean): Promise<Record<string, unknown>> => {
      let row = newest();
      for (let attempt = 0; attempt < 40 && !accept(row); attempt += 1) {
        await new Promise((resolve) => setTimeout(resolve, 500));
        row = newest();
      }
      // The query blocks this process, the fake provider included: let it see the connections that closed meanwhile.
      await new Promise((resolve) => setTimeout(resolve, 200));
      return row;
    };
    const cron = async () => (await fetch(`${ORIGIN}/__scheduled?cron=${encodeURIComponent('* * * * *')}`)).arrayBuffer();
    /** Lets the waiting rows' time come, as the clock would. */
    const due = () => query("UPDATE email_outbox SET next_attempt_at = 1 WHERE status = 'pending'");
    const tried = (row: Record<string, unknown>) => row.status !== 'sending' && (Number(row.attempts) > 0 || row.last_error_code !== null);
    const detail = (row: Record<string, unknown>) => `status=${String(row.status)} code=${String(row.last_error_code)} attempts=${String(row.attempts)}`;

    const good = address('good');
    check('givenProviderTransport_whenSubmittingOnWorkerd_thenAccepted', (await submit(good)).status === 202);
    let row = await settled((entry) => entry.status === 'sent');
    const [call] = provider.to(good);
    check('givenProviderAccepts_whenDispatchedOnWorkerd_thenSentWithItsId', row.status === 'sent' && row.provider_message_id === [...provider.accepted.values()][0]?.id && row.wiped === 1, detail(row));
    check('givenRequestToTheProvider_whenReceived_thenKeyIdempotencyKeyAndUserAgent', call !== undefined && call.path === '/emails' && call.headers.authorization === `Bearer ${apiKey}`
      && /^[0-9a-f-]{36}\.1$/.test(String(call.headers['idempotency-key'])) && Boolean(call.headers['user-agent']) && call.headers['content-type'] === 'application/json');
    const unsubscribe = /<http:\/\/127\.0\.0\.1:8787(\/api\/v1\/waitlist\/unsubscribe\/u1\.[A-Za-z0-9._-]+)>/.exec(call?.mail.headers['List-Unsubscribe'] ?? '')?.[1];
    check('givenSentConfirmation_whenHeadersInspected_thenListUnsubscribeAndPostPresent', unsubscribe !== undefined && call!.mail.headers['List-Unsubscribe-Post'] === 'List-Unsubscribe=One-Click' && call!.mail.from === sender());
    check('givenMail_whenRead_thenBothPartsNameTheSenderAndThePostalAddress', [call!.mail.text, call!.mail.html].every((part) => part.includes('This email is sent by a test Worker, no postal address (test mail).')));
    check('givenOneClickLinkOfThatMail_whenPosted_thenUnsubscribed', (await oneClick(unsubscribe!)).status === 200);

    const invalid = address('invalid');
    await submit(invalid);
    row = await settled((entry) => entry.status === 'failed');
    check('givenProvider422_whenDispatchedOnWorkerd_thenFailedForGood', row.status === 'failed' && row.last_error_code === 'rejected_permanent' && row.wiped === 1, detail(row));

    // The unknown outcomes: a 5xx, an answer that never arrives, a redirect and a provider that stays silent.
    for (const [name, code] of [['error', 'provider_unavailable'], ['lost', 'provider_unavailable'], ['moved', 'provider_unavailable'], ['silent', 'timeout']] as const) {
      const to = address(name);
      await submit(to);
      row = await settled((entry) => entry.last_error_code !== null);
      check(`givenUnknownOutcome_whenDispatchedOnWorkerd_thenWaitsForARetry (${name})`, row.status === 'pending' && row.last_error_code === code && provider.to(to).length === 1, detail(row));
      if (name === 'silent') check('givenSilentProvider_whenTheTimeoutPasses_thenTheRequestIsAborted', provider.to(to)[0]!.aborted);
      due();
      await cron();
      row = await settled((entry) => entry.status === 'sent');
      const calls = provider.to(to);
      check(`givenUnknownOutcome_whenRetried_thenSameKeySameBodyAndOneMail (${name})`, row.status === 'sent' && calls.length === 2 && calls[0]!.raw === calls[1]!.raw
        && calls[0]!.headers['idempotency-key'] === calls[1]!.headers['idempotency-key'] && [...provider.accepted.values()].filter((mail) => mail.raw === calls[0]!.raw).length === 1, `${detail(row)} calls=${calls.length}`);
    }
    check('givenRedirectOfTheProvider_whenAnswered_thenNeverFollowed', provider.calls.every((entry) => entry.path === '/emails'));

    const huge = address('huge');
    await submit(huge);
    row = await settled((entry) => entry.status === 'sent');
    check('givenHugeAnswer_whenRead_thenReadingStopsAndTheMailCountsAsSent', row.status === 'sent' && row.provider_message_id === null && provider.to(huge)[0]!.aborted, detail(row));

    const limited = address('limited');
    await submit(limited);
    row = await settled(tried);
    check('givenProvider429_whenDispatchedOnWorkerd_thenHeldForRetryAfter', row.status === 'pending' && row.last_error_code === 'rate_limited' && row.attempts === 0
      && Number(query("SELECT next_attempt_at - (CAST(strftime('%s', 'now') AS INTEGER) * 1000) AS wait FROM email_outbox WHERE last_error_code = 'rate_limited'")[0]!.wait) > 580_000, detail(row));
    const waiting = address('waiting');
    await submit(waiting);
    await cron();
    await new Promise((resolve) => setTimeout(resolve, 1000));
    check('givenHold_whenAnotherMailIsDue_thenTheProviderIsNotCalled', provider.to(waiting).length === 0 && provider.to(limited).length === 1);
    const counted = query("SELECT sum(count) AS n FROM rate_counter WHERE scope = 'global_send_day'")[0]!.n;
    check('givenRefusalsAndRetries_whenCounted_thenTheBudgetHoldsOneCountPerAcceptedMail', counted === provider.accepted.size, `counted=${String(counted)} accepted=${provider.accepted.size}`);

    // The provider's events, for the mail that still waits.
    const event = (to: string, bounce = 'Permanent', subject = 'x') => ({ type: 'email.bounced', data: { from: sender(), to: [to], subject, bounce: { type: bounce } } });
    const post = (body: unknown, change: Record<string, string> = {}, id?: string) => {
      const signed = signedEvent(eventsKey, body, Date.now(), id);
      return fetch(`${ORIGIN}/api/v1/provider-events`, { method: 'POST', body: signed.body, headers: { ...signed.headers, ...change } });
    };
    const suppressed = () => JSON.stringify(query("SELECT (SELECT count(*) FROM waitlist_entry WHERE suppressed = 1) AS entries, (SELECT count(*) FROM withdrawal_ledger WHERE kind = 'suppressed') AS ledger, (SELECT max(recorded_at) FROM withdrawal_ledger WHERE kind = 'suppressed') AS at"));
    const none = suppressed();
    const forged = await post(event(waiting), { 'svix-signature': `v1,${Buffer.alloc(32).toString('base64')}` });
    check('givenUnsignedProviderEvent_whenPostedOnWorkerd_thenUnauthorizedAndNothingChanged', forged.status === 401 && (await forged.json() as { code: string }).code === 'invalid-signature' && suppressed() === none);
    check('givenSoftBounce_whenPostedOnWorkerd_thenAcceptedAndNothingChanged', (await post(event(waiting, 'Transient'))).status === 200 && suppressed() === none);
    check('givenLargeSignedEvent_whenPostedOnWorkerd_thenAccepted', (await post(event(waiting, 'Transient', 'x'.repeat(30_000)))).status === 200);
    check('givenEventOverTheLimit_whenPostedOnWorkerd_thenPayloadTooLarge', (await post(event(waiting, 'Transient', 'x'.repeat(70_000)))).status === 413);
    check('givenHardBounce_whenPostedOnWorkerd_thenReceived', (await post(event(waiting), {}, 'msg_integration')).status === 200);
    row = newest();
    const once = suppressed();
    check('givenHardBounceNotice_whenProcessedOnWorkerd_thenEntrySuppressedAndQueuedMailCancelled', row.status === 'cancelled' && row.last_error_code === 'suppressed' && row.wiped === 1 && /"entries":1,"ledger":1,/.test(once), detail(row));
    check('givenDuplicateEvent_whenPostedOnWorkerd_thenNothingMoreChanges', (await post(event(waiting), {}, 'msg_integration')).status === 200 && suppressed() === once);

    due();
    await cron();
    await new Promise((resolve) => setTimeout(resolve, 1000));
    check('givenRetryAfterPassed_whenCronRuns_thenTheHeldMailIsSentAndNoneToTheSuppressedAddress', provider.to(limited).length === 2 && provider.to(waiting).length === 0
      && query("SELECT count(*) AS n FROM email_outbox WHERE status = 'sent'")[0]!.n === provider.accepted.size);
    await stopDev();

    const log = readFileSync(path.join(WORK, 'mail.log'), 'utf8');
    const own = log.split('\n').filter((line) => line.includes('{"route":'));
    check('givenMailLogLines_whenScanned_thenNoAddressTokenKeyOrProviderText', own.length > 10 && own.every((line) => !/@|[um]1\.|re_test_|whsec_|svix|msg_|refused for|\/api\//.test(line)), `lines=${own.length}`);
    // Wrangler's own lines too: no key of the provider, no address and no confirmation or manage token.
    check('givenWholeServerLog_whenScanned_thenNoProviderKeyOrAddress', ![apiKey, eventsKey, '@integration.test', SENDER_ADDRESS, '#token=', 'refused for'].some((value) => log.includes(value)));
  } finally {
    await stopDev();
    await provider.close();
  }
}

/** 8. The first production set-up and every production tool, with `--remote` answered by a local D1. */
async function productionTools(): Promise<void> {
  const home = path.join(WORK, 'production');
  const state = path.join(home, 'state');
  mkdirSync(home);
  const site = productionSite(home, `
import { spawnSync } from 'node:child_process';
const args = process.argv.slice(2);
if (args[1] === 'info') {
  console.log('{"uuid":"${PRODUCTION_ID}","name":"waitlist"}');
  process.exit(0);
}
if (!args.includes('--remote')) throw new Error('production is remote only');
const local = args.flatMap((arg) => (arg === '--remote' ? ['--local', '--persist-to', ${JSON.stringify(state)}] : [arg]));
process.exitCode = spawnSync(${JSON.stringify(WRANGLER)}, local, { stdio: 'inherit' }).status ?? 1;
`);
  const env = {
    CI: '1', WRANGLER_SEND_METRICS: 'false', HOME: WORK, XDG_CONFIG_HOME: path.join(WORK, '.config'),
    MARKETING_PRODUCTION_D1_DATABASE_ID: PRODUCTION_ID, MARKETING_PREVIEW_D1_DATABASE_ID: PREVIEW_ID,
  };
  const config = renderProduction(site, 'tools', path.join(home, 'wrangler.production-tools.json'));
  const migrations = renderProduction(site, 'migrations', path.join(home, 'wrangler.production-migrations.json'));
  const shim = path.join(site, 'deploy', 'node_modules', '.bin', 'wrangler');
  const remote = (args: string[]) => execFileSync(shim, [...args, '--remote'], { encoding: 'utf8', stdio: ['ignore', 'pipe', 'pipe'], env: { ...process.env, ...env } });
  const query = (sql: string) => {
    const output = remote(['d1', 'execute', 'waitlist', '--config', migrations, '--json', '--command', sql]);
    return (JSON.parse(output.slice(output.indexOf('['))) as { results: Record<string, unknown>[] }[])[0]!.results;
  };
  const count = (table: string) => Number(query(`SELECT count(*) AS n FROM ${table}`)[0]!.n);

  remote(['d1', 'migrations', 'apply', 'waitlist', '--config', migrations]);
  check('givenProductionMigrationCommand_whenApplied_thenTheSchemaWithoutTheCaptureSink',
    dumpRows(query('SELECT type, name, sql FROM sqlite_master') as { type: unknown; name: unknown; sql: unknown }[]) === readFileSync(path.join(SITE, 'worker', 'schema.snapshot.sql'), 'utf8'));
  const keyDirectory = path.join(home, 'keys');
  execFileSync(process.execPath, [path.join(site, 'tools', 'waitlist-keygen.ts'), '--environment', 'production', '--out', keyDirectory], { stdio: ['ignore', 'ignore', 'pipe'] });
  const keyFile = path.join(keyDirectory, 'keys.json');
  const keys = JSON.parse(readFileSync(keyFile, 'utf8')) as Keys;

  let printed = '';
  const logs = path.join(home, 'logs');
  /** One production tool; with `typed`, at a terminal and with --execute. */
  const production = (name: string, args: string[], options: { typed?: string; input?: string } = {}) => {
    const result = runTool({
      // Wrangler's own log directory: the tools must leave it empty.
      site, tool: name, env: { ...env, NODE_OPTIONS: `--import=${healthStub(home)}`, WAITLIST_MAINTENANCE: name === 'waitlist-restore.ts' ? 'on' : 'off', WRANGLER_LOG_PATH: logs },
      args: [...args, ...(name === 'waitlist-d1-verify.ts' ? [] : ['--keys', keyFile]), '--config', config, '--environment', 'production', '--remote', ...(options.typed === undefined ? [] : ['--execute'])], ...options,
    });
    printed += result.stdout + result.stderr;
    return result;
  };
  const verified = production('waitlist-d1-verify.ts', [], { typed: 'verify on production' });
  check('givenApprovedVerification_whenRunOnProductionsD1_thenEveryCheckPasses', verified.status === 0 && verified.stdout.match(/"result":"PASS"/g)?.length === 4);
  const [stays, leaves] = [`stays-${toHex(randomBytes(4))}@integration.test`, `leaves-${toHex(randomBytes(4))}@integration.test`] as [string, string];
  for (const email of [stays, leaves]) query(await entrySql(keys, email));
  const status = production('waitlist-status.ts', []);
  check('givenProductionStatus_whenRunOnD1_thenCounts', status.stdout === '{"entry_confirmed":2,"suppressed_all":0}\n', status.stdout || status.stderr);
  const leads = path.join(home, 'leads.csv');
  const exported = production('waitlist-export.ts', ['--out', leads], { typed: 'export 2 on production' });
  check('givenApprovedExport_whenRunOnD1_thenEveryAddressDecryptedIntoAPrivateFile', exported.status === 0 && [stays, leaves].every((email) => readFileSync(leads, 'utf8').includes(email)) && (statSync(leads).mode & 0o777) === 0o600);
  const revoked = production('waitlist-revoke.ts', [], { typed: 'revoke 1 on production', input: stays });
  check('givenApprovedRevocation_whenRunOnD1_thenOneEpochMoved', revoked.status === 0 && Number(query('SELECT sum(manage_epoch) AS n FROM waitlist_entry')[0]!.n) === 3);
  const sent = production('waitlist-send.ts', ['--template', 'beta-update-t1-placeholder'], { typed: 'send 2 on production' });
  check('givenApprovedSend_whenRunOnD1_thenQueued', sent.status === 0 && sent.stdout.includes('{"queued":2}') && count('email_outbox') === 2);

  // The restore, with a copy of the local state as Time Travel's stand-in.
  await new Promise((resolve) => setTimeout(resolve, 1100));
  cpSync(state, `${state}-point`, { recursive: true });
  const point = new Date().toISOString();
  await new Promise((resolve) => setTimeout(resolve, 1100));
  const dryRun = production('waitlist-erase.ts', [], { input: leaves });
  check('givenDryRunOfAnErasure_whenRunOnD1_thenNothingErased', dryRun.stdout === '{"dryRun":true,"entriesToErase":1,"entriesUnreadable":0}\n' && count('waitlist_entry') === 2);
  const erased = production('waitlist-erase.ts', [], { typed: 'erase 1 on production', input: leaves });
  check('givenApprovedErasure_whenRunOnD1_thenEntryAndItsMailGone', erased.status === 0 && count('waitlist_entry') === 1 && count('email_outbox') === 1 && count('withdrawal_ledger') === 1);
  const file = path.join(home, 'restore.json');
  const ledger = production('waitlist-restore.ts', ['export', '--origin', PRODUCTION_ORIGIN, '--out', file], { typed: 'export 1 ledger rows on production' });
  rmSync(state, { recursive: true, force: true });
  cpSync(`${state}-point`, state, { recursive: true });
  const back = count('waitlist_entry');
  const applied = production('waitlist-restore.ts', ['apply', '--origin', PRODUCTION_ORIGIN, '--export', file, '--point', point], { typed: 'apply 1 ledger rows on production' });
  check('givenRestoreBeforeAnErasure_whenAppliedOnProductionsD1_thenErasedAgainAndNoMailLeft', ledger.status === 0 && back === 2 && applied.status === 0 && count('waitlist_entry') === 1
    && Number(query("SELECT count(*) AS n FROM email_outbox WHERE status IN ('pending', 'sending')")[0]!.n) === 0 && count('restore_lock') === 0, `back=${back} apply=${applied.status}`);
  check('givenProductionTools_whenRunOnRealWrangler_thenNoLogFile', !existsSync(logs));
  // The control: Wrangler does write there when the tools' setting is missing.
  execFileSync(WRANGLER, ['d1', 'execute', 'waitlist', '--local', '--persist-to', state, '--config', config, '--json', '--command', 'SELECT 1'], { stdio: 'ignore', env: { ...process.env, ...env, WRANGLER_LOG_PATH: logs } });
  check('givenWranglerWithoutTheSetting_whenRun_thenALogFile', existsSync(logs) && readdirSync(logs).length > 0);
  const values = Object.values(keys).flatMap((value) => (typeof value === 'string' ? [value] : Object.values(value)));
  check('givenProductionTools_whenTheirOutputScanned_thenNoAddressAndNoKey', !printed.includes('@') && values.every((value) => !printed.includes(value)));
}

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
    // This suite is one client with more sign-ups than a person makes in an hour; the burst at its end meets the binding's limit.
    vars: { ...local.vars as Record<string, string>, BUDGET_IP_SUBMIT_HOUR: '200' },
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

  // 3b. The country of a new sign-up, from request.cf on workerd (MW.8). A refusal leaves the database as it was.
  const { countries } = parseCountryRules(listedCountryRules);
  const offList = [...ISO_3166_1].find((code) => !countries.includes(code))!;
  const tables = d1("SELECT name FROM sqlite_master WHERE type = 'table' AND name NOT LIKE 'sqlite_%' AND name NOT LIKE '_cf_%' AND name NOT LIKE 'd1_%' ORDER BY name").map((entry) => String(entry.name));
  const contents = () => JSON.stringify(tables.map((table) => d1(`SELECT * FROM ${table}`)));
  const untouched = contents();
  for (const [country, code] of [[offList, 'country-not-open'], ['XX', 'country-unknown'], ['T1', 'country-unknown'], [null, 'country-unknown']] as const) {
    const refusedSignUp = await submitPatiently(submission('refused@integration.test'), reported(country));
    const problem = await refusedSignUp.json() as { code?: string };
    check(`givenCountryNotOpen_whenSubmittingOnWorkerd_thenForbidden (${String(country)})`, refusedSignUp.status === 403 && problem.code === code, `status=${refusedSignUp.status} code=${problem.code}`);
  }
  check('givenRefusedSignUps_whenTheDatabaseIsCompared_thenNothingWasWritten', tables.length >= 11 && contents() === untouched, `tables=${tables.length}`);
  const abroad = `abroad-${toHex(randomBytes(4))}@integration.test`;
  check('givenListedCountry_whenSubmittingOnWorkerd_thenAccepted', (await submitPatiently(submission(abroad), reported(countries[0]!))).status === 202);
  const [abroadMail] = await waitForMail(abroad, captureKey);
  check('givenAnotherCountry_whenConfirmingOnWorkerd_thenConfirmed', (await fetch(`${ORIGIN}/api/v1/waitlist/confirmations`, json({ token: abroadMail!.confirm }, reported(offList)))).status === 200);
  check('givenAnotherCountry_whenErasingOnWorkerd_thenErased', (await fetch(`${ORIGIN}/api/v1/waitlist/erasure`, json({ manageToken: abroadMail!.manage }, reported('T1')))).status === 200);

  // 3c. The end of the waitlist, for requests that name a time (MW.8): this suite works on every day.
  const end = parseWaitlistEnd(listedWaitlistEnd)!;
  const claimedAt = (time: number) => ({ [TEST_TIME_HEADER]: new Date(time).toISOString() });
  const beforeTheEnd = contents();
  const late = await fetch(`${ORIGIN}/api/v1/waitlist`, json(submission('late@integration.test'), { 'Idempotency-Key': crypto.randomUUID(), ...claimedAt(end.signUpsEnd) }));
  check('givenTheEnd_whenSubmittingOnWorkerd_thenGoneAndNothingWritten', late.status === 410 && (await late.json() as { code: string }).code === 'waitlist-closed' && contents() === beforeTheEnd);
  const afterDeletion = await fetch(`${ORIGIN}/api/v1/waitlist/unsubscribe`, json({ manageToken: abroadMail!.manage }, claimedAt(end.storageEnds)));
  check('givenTheDeletion_whenAnOldLinkIsUsedOnWorkerd_thenCalmAnswerAndNothingWritten', afterDeletion.status === 200 && (await afterDeletion.json() as { status: string }).status === 'already-deleted' && contents() === beforeTheEnd);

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
  const queued = tool('waitlist-send.ts', ['--template', 'beta-update-t1-placeholder']);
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
  // Two people with the design-partner choice and answers: one will take them back after the point (MW.8).
  const withdraws = `restore-c-${toHex(randomBytes(4))}@integration.test`;
  const keeps = `restore-d-${toHex(randomBytes(4))}@integration.test`;
  for (const email of [withdraws, keeps]) {
    await submitPatiently({ ...submission(email), designPartnerContact: true });
    const [mail] = await waitForMail(email, captureKey);
    const { followUpToken } = await (await fetch(`${ORIGIN}/api/v1/waitlist/confirmations`, json({ token: mail!.confirm }))).json() as { followUpToken: string };
    await fetch(`${ORIGIN}/api/v1/waitlist/follow-up`, json({ followUpToken, formVersion: CURRENT_FORM, useCase: 'exploring' }));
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
  const withdrawsMail = (await mailFor(withdraws, captureKey))[0]!;
  const withdrawal = () => fetch(`${ORIGIN}/api/v1/waitlist/design-partner-withdrawal`, json({ manageToken: withdrawsMail.manage }));
  const taken = [await snapshot(await withdrawal()), await snapshot(await withdrawal())];
  check('givenDesignPartnerChoice_whenWithdrawnTwiceOnWorkerd_thenSameAnswer', taken[0]!.startsWith('200\n') && taken[0] === taken[1]);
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
  const choice = (email: string) => hashOf(email).then((hash) => JSON.stringify(d1(`SELECT status, design_partner_contact AS partner, (SELECT count(*) FROM follow_up_answer a WHERE a.entry_id = e.id) AS answers FROM waitlist_entry e WHERE hex(email_hash) = '${hash}'`)));
  check('givenRestoreBeforeAWithdrawnChoice_whenReconciledOnD1_thenChoiceAndAnswersStayGone', await choice(withdraws) === '[{"status":"confirmed","partner":0,"answers":0}]', await choice(withdraws));
  check('givenRestoreWithAStandingChoice_whenReconciledOnD1_thenItStays', await choice(keeps) === '[{"status":"confirmed","partner":1,"answers":1}]', await choice(keeps));
  const reconciled = tool('waitlist-restore-drill.ts', ['verify', '--state', drillState, '--expect', 'reconciled']);
  check('givenRestoreApplied_whenDrillVerified_thenItsUnsubscribeAndErasureHold', reconciled.status === 0, reconciled.out.at(-1) ?? '');
  check('givenRestoredOutboxRows_whenRestoreCompletesOnD1_thenNoneSendable', JSON.stringify(d1("SELECT count(*) AS n FROM email_outbox WHERE status IN ('pending', 'sending')")) === '[{"n":0}]');
  const state = () => JSON.stringify(d1('SELECT id, status, manage_epoch, purge_after, design_partner_contact, (SELECT count(*) FROM consent_event c WHERE c.entry_id = e.id) AS events FROM waitlist_entry e ORDER BY id'));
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

  await realMail(local);
  await productionTools();
}

try {
  await main();
} catch (error) {
  check('integration suite completed', false, error instanceof Error ? error.message.split('\n')[0]! : 'error');
  // Wrangler's own lines of the dev server, without request paths (they carry link tokens).
  const log = ['dev.log', 'mail.log'].flatMap((name) => (existsSync(path.join(WORK, name)) ? readFileSync(path.join(WORK, name), 'utf8').split('\n') : []));
  for (const line of log.filter((entry) => !/\/api\/|@|u1\.|m1\.|token/.test(entry)).slice(-25)) console.log(`dev.log: ${line}`);
} finally {
  await stopDev();
  rmSync(WORK, { recursive: true, force: true, maxRetries: 3 });
}
console.log(JSON.stringify({ failures }));
process.exitCode = failures === 0 ? 0 : 1;
