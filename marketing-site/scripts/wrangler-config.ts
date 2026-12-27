// Renders the deployed wrangler.json of one environment from the reviewed template
// worker/wrangler.template.json (MW.5; plan 15 MW.5; MW-D23 to MW-D25; SEC-18, SEC-19; the
// maintainer's requirements 3 and 5 of 2026-12-16) and refuses anything outside its rules:
//   - a key outside the allowlist, at the top level or inside assets, D1, rate limits, triggers or
//     observability (no mail binding anywhere: the one mail provider is an HTTPS API);
//   - the preview: the Worker marketing-preview on workers.dev with Version URLs off, its own database
//     waitlist-preview (never production's name or id), its workers.dev origin, prev- key versions, no
//     mail binding or provider credential;
//   - production: the Worker marketing with workers_dev and preview_urls off, prod- key versions only,
//     no Turnstile test credential (in vars or in the site's sitekey), the site's own origin, which is no
//     placeholder, the resend transport and no placeholder consent text or mail template;
//   - both: exactly the six rate-limit bindings and the two crons the Worker reads, invocation logs
//     off (a one-click path holds a token), no secret in vars, and the Worker's own configuration check
//     (worker/src/config.ts checkVars) on the vars.
// Purposes: deploy (the default; the artefact's relative paths, ${D1_DATABASE_ID} kept unless an id is
// given), and, for the maintainer's machine, tools, migrations and, for the preview only,
// migrations-preview (absolute paths of this checkout and the environment's database id; never
// committed). They follow the same rules as the deployed configuration, so production's are refused as
// long as its domain, its texts or its Turnstile widget are placeholders.
// Usage: node scripts/wrangler-config.ts --environment preview|production --out FILE [--site-origin URL]
//          [--database-id ID] [--production-database-id ID] [--preview-database-id ID] [--purpose deploy|tools|migrations|migrations-preview]
import { readFileSync, rmSync, writeFileSync } from 'node:fs';
import path from 'node:path';
import { parseArgs } from 'node:util';
import { PREVIEW_ORIGIN } from '../src/config/deployment.ts';
import { siteOrigin } from '../src/config/site.ts';
import { turnstile } from '../src/config/waitlist.ts';
import { isTurnstileTestCredential } from '../worker/src/challenge.ts';
import { checkVars, ConfigError, placeholderLegalInUse, productionCredentialProblems, type Env } from '../worker/src/config.ts';
import { DAILY_CRON } from '../worker/src/scheduled.ts';

const SITE = path.resolve(import.meta.dirname, '..');
export const TEMPLATE = path.join(SITE, 'worker', 'wrangler.template.json');

export type Environment = 'preview' | 'production';
export type Purpose = 'deploy' | 'tools' | 'migrations' | 'migrations-preview';

export interface D1Binding { binding: string; database_name: string; database_id: string; migrations_dir?: string; migrations_table?: string }
export interface WranglerConfig {
  name: string;
  main: string;
  compatibility_date: string;
  workers_dev: boolean;
  preview_urls: boolean;
  no_bundle: boolean;
  find_additional_modules: boolean;
  upload_source_maps: boolean;
  keep_vars: boolean;
  send_metrics: boolean;
  assets?: { directory: string; binding: string; run_worker_first: string[]; not_found_handling: string; html_handling: string };
  d1_databases: D1Binding[];
  ratelimits: { name: string; namespace_id: string; simple: { limit: number; period: number } }[];
  triggers: { crons: string[] };
  observability: { enabled: boolean; head_sampling_rate?: number; logs?: { enabled?: boolean; invocation_logs?: boolean; persist?: boolean }; traces?: { enabled?: boolean } };
  vars: Record<string, string>;
}
export interface Template { common: Partial<WranglerConfig>; preview: Partial<WranglerConfig>; production: Partial<WranglerConfig> }

const TOP_LEVEL = ['name', 'main', 'compatibility_date', 'workers_dev', 'preview_urls', 'no_bundle', 'find_additional_modules', 'upload_source_maps',
  'keep_vars', 'send_metrics', 'assets', 'd1_databases', 'ratelimits', 'triggers', 'observability', 'vars'];
const ALLOWED: ReadonlySet<string> = new Set(TOP_LEVEL);
const NESTED: Record<string, ReadonlySet<string>> = {
  assets: new Set(['directory', 'binding', 'run_worker_first', 'not_found_handling', 'html_handling']),
  d1: new Set(['binding', 'database_name', 'database_id', 'migrations_dir', 'migrations_table']),
  ratelimit: new Set(['name', 'namespace_id', 'simple']),
  triggers: new Set(['crons']),
  observability: new Set(['enabled', 'head_sampling_rate', 'logs', 'traces']),
  logs: new Set(['enabled', 'invocation_logs', 'persist']),
  traces: new Set(['enabled']),
};
const RATE_LIMITS = ['RL_SUBMIT', 'RL_CONFIRM', 'RL_FOLLOW_UP', 'RL_MANAGE', 'RL_ONE_CLICK', 'RL_PROVIDER_EVENTS'];
const CRONS = ['* * * * *', DAILY_CRON];
const SECRET_NAMES = /^(?:EMAIL_HASH_KEYS|EMAIL_ENC_KEYS|MANAGE_LINK_KEYS|CAPTURE_KEYS|RATE_BUCKET_KEY|TURNSTILE_SECRET|MAINTENANCE_MODE|PROVIDER_EVENTS_KEY|RESEND_API_KEY|MAIL_SENDER_NAME|MAIL_POSTAL_ADDRESS|MAIL_REPLY_TO)$/;
const IDENTITY: Record<Environment, { name: string; database: string; workersDev: boolean; prefix: string }> = {
  preview: { name: 'marketing-preview', database: 'waitlist-preview', workersDev: true, prefix: 'prev-' },
  production: { name: 'marketing', database: 'waitlist', workersDev: false, prefix: 'prod-' },
};
const UUID = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/;
export const DATABASE_PLACEHOLDER = '${D1_DATABASE_ID}';
const ORIGIN_PLACEHOLDER = '${SITE_ORIGIN}';

export function loadTemplate(file = TEMPLATE): Template {
  const raw = JSON.parse(readFileSync(file, 'utf8')) as Template & { $comment?: string };
  return { common: raw.common, preview: raw.preview, production: raw.production };
}

function extra(value: unknown, allowed: ReadonlySet<string>, where: string): string[] {
  if (typeof value !== 'object' || value === null || Array.isArray(value)) return [`${where} is not an object`];
  return Object.keys(value).filter((key) => !allowed.has(key)).map((key) => `${where}.${key} is not in the key allowlist`);
}

/** Every rule the configuration of `environment` breaks; `site` carries the site build's own sitekey. */
export function configProblems(config: WranglerConfig, environment: Environment, site: { siteSitekey?: string } = {}): string[] {
  const problems: string[] = [];
  const identity = IDENTITY[environment];
  for (const key of Object.keys(config)) if (!ALLOWED.has(key)) problems.push(`${key} is not in the key allowlist of the ${environment} configuration`);
  if (config.assets !== undefined) problems.push(...extra(config.assets, NESTED.assets!, 'assets'));
  problems.push(...extra(config.triggers, NESTED.triggers!, 'triggers'), ...extra(config.observability, NESTED.observability!, 'observability'));
  if (config.observability?.logs !== undefined) problems.push(...extra(config.observability.logs, NESTED.logs!, 'observability.logs'));
  if (config.observability?.traces !== undefined) problems.push(...extra(config.observability.traces, NESTED.traces!, 'observability.traces'));
  if (config.observability?.logs?.invocation_logs !== false) problems.push('observability.logs.invocation_logs must be false: invocation logs record request URLs, and a one-click path holds a token');

  if (config.name !== identity.name) problems.push(`name must be ${identity.name}`);
  if (config.workers_dev !== identity.workersDev) problems.push(`workers_dev must be ${identity.workersDev} on ${environment} (MW-D24)`);
  if (config.preview_urls !== false) problems.push('preview_urls must be false (MW-D24: no Version URL serves another version)');
  if (config.no_bundle !== true || config.find_additional_modules !== false) problems.push('no_bundle must be true and find_additional_modules false: the deploy uploads the built bundle as it is');
  if (config.upload_source_maps !== false || config.keep_vars !== false || config.send_metrics !== false) problems.push('upload_source_maps, keep_vars and send_metrics must be false');

  if (!Array.isArray(config.d1_databases) || config.d1_databases.length !== 1) {
    problems.push('the configuration must bind exactly one D1 database');
  } else {
    const [database] = config.d1_databases as [D1Binding];
    problems.push(...extra(database, NESTED.d1!, 'd1_databases[0]'));
    if (database.binding !== 'DB') problems.push('d1_databases[0].binding must be DB');
    if (database.database_name !== identity.database) problems.push(`d1_databases[0].database_name must be ${identity.database} on ${environment}`);
    if (database.database_id !== DATABASE_PLACEHOLDER && !UUID.test(database.database_id)) problems.push('d1_databases[0].database_id must be a database id or the placeholder');
  }
  const limits = Array.isArray(config.ratelimits) ? config.ratelimits : [];
  for (const [index, limit] of limits.entries()) problems.push(...extra(limit, NESTED.ratelimit!, `ratelimits[${index}]`));
  if (JSON.stringify(limits.map((limit) => limit.name)) !== JSON.stringify(RATE_LIMITS)) problems.push(`ratelimits must be exactly ${RATE_LIMITS.join(', ')}`);
  if (JSON.stringify(config.triggers?.crons) !== JSON.stringify(CRONS)) problems.push(`triggers.crons must be exactly ${CRONS.join(' and ')} (the dispatch and the daily cleanup or preview purge)`);

  const vars = config.vars ?? {};
  for (const [name, value] of Object.entries(vars)) {
    if (typeof value !== 'string') problems.push(`vars.${name} is not a string`);
    if (SECRET_NAMES.test(name)) problems.push(`vars.${name}: a secret is set with wrangler secret put, never in the configuration`);
    if (typeof value === 'string' && value.includes('${')) problems.push(`vars.${name} still holds a placeholder`);
  }
  if (vars.ENVIRONMENT !== environment) problems.push(`vars.ENVIRONMENT must be ${environment}`);
  for (const name of ['EMAIL_HASH_KEY_ID', 'EMAIL_ENC_KEY_ID', 'MANAGE_LINK_KEY_ID', 'CAPTURE_KEY_ID']) {
    const id = vars[name];
    if (id !== undefined && !id.startsWith(identity.prefix)) problems.push(`vars.${name} must be a ${identity.prefix} key version on ${environment} (MW-D24)`);
  }
  if (environment === 'preview') {
    if (vars.CAPTURE_KEY_ID === undefined) problems.push('vars.CAPTURE_KEY_ID: the preview runs the capture transport');
    if (!PREVIEW_ORIGIN.test(vars.SITE_ORIGIN ?? '')) problems.push('vars.SITE_ORIGIN must be https://marketing-preview.<account subdomain>.workers.dev on the preview');
  } else {
    if (vars.SITE_ORIGIN !== siteOrigin) problems.push('vars.SITE_ORIGIN must be the site origin of src/config/site.ts on production');
    problems.push(...productionCredentialProblems(vars));
    if (placeholderLegalInUse()) problems.push('the consent notice or a mail template is a placeholder (legal/notices.json): production needs the final texts, accepted by the maintainer (MW.8)');
    if (site.siteSitekey !== undefined && isTurnstileTestCredential(site.siteSitekey)) {
      problems.push("the site's Turnstile sitekey is a Cloudflare test key (src/config/waitlist.ts): production needs its own widget's sitekey (MW.6)");
    }
  }
  try {
    checkVars(vars as unknown as Env);
  } catch (error) {
    problems.push(`the Worker's configuration check refuses these vars: ${error instanceof ConfigError ? error.code : 'error'}`);
  }
  return problems;
}

export interface RenderOptions {
  environment: Environment;
  /** The preview's workers.dev origin (production's is always src/config/site.ts's). */
  siteOrigin?: string;
  databaseId?: string;
  /** Production's database id, if one exists: the preview is refused if it names it. */
  productionDatabaseId?: string;
  /** The preview's database id: production is refused if it names it. */
  previewDatabaseId?: string;
  purpose?: Purpose;
}

/** The configuration of one environment and every rule it breaks (an empty list is the only success). */
export function renderConfig(template: Template, options: RenderOptions): { config: WranglerConfig; problems: string[] } {
  const { environment } = options;
  const purpose = options.purpose ?? 'deploy';
  const own = template[environment];
  const config = JSON.parse(JSON.stringify({ ...template.common, ...own, vars: { ...template.common.vars, ...own.vars } })) as WranglerConfig;
  const problems: string[] = [];
  const origin = environment === 'preview' ? (options.siteOrigin ?? '') : (options.siteOrigin ?? siteOrigin);
  if (config.vars.SITE_ORIGIN !== ORIGIN_PLACEHOLDER) problems.push('the template must hold the SITE_ORIGIN placeholder');
  config.vars.SITE_ORIGIN = origin;
  const database = config.d1_databases?.[0];
  if (database !== undefined && options.databaseId !== undefined) database.database_id = options.databaseId;
  if (options.databaseId !== undefined && options.productionDatabaseId !== undefined && environment === 'preview' && options.databaseId === options.productionDatabaseId) {
    problems.push('the preview must never bind the production database (MW-D24)');
  }
  if (options.databaseId !== undefined && environment === 'production' && options.databaseId === options.previewDatabaseId) {
    problems.push('production must never bind the preview database (MW-D24)');
  }
  if (purpose !== 'deploy') {
    if (database === undefined || !UUID.test(database.database_id)) problems.push(`the ${purpose} configuration needs the database id (--database-id)`);
    // The maintainer's local configuration: this checkout's paths; never deployed (no assets).
    delete config.assets;
    config.main = path.join(SITE, 'worker', 'src', 'index.ts');
    if (database !== undefined) {
      const sink = purpose === 'migrations-preview';
      if (sink && environment !== 'preview') problems.push('the capture sink migrations are for the preview only (MW-D23)');
      database.migrations_dir = path.join(SITE, 'worker', sink ? 'migrations-preview' : 'migrations');
      database.migrations_table = sink ? 'd1_migrations_preview' : 'd1_migrations';
    }
  }
  problems.push(...configProblems(config, environment, { siteSitekey: turnstile.sitekey }));
  return { config, problems };
}

if (import.meta.main) {
  const { values } = parseArgs({
    options: {
      environment: { type: 'string' }, out: { type: 'string' }, 'site-origin': { type: 'string' }, 'database-id': { type: 'string' },
      'production-database-id': { type: 'string' }, 'preview-database-id': { type: 'string' }, purpose: { type: 'string', default: 'deploy' },
    },
  });
  const environment = values.environment;
  const purpose = values.purpose as Purpose;
  if ((environment !== 'preview' && environment !== 'production') || values.out === undefined || !['deploy', 'tools', 'migrations', 'migrations-preview'].includes(purpose)) {
    console.error('wrangler-config: usage: --environment preview|production --out FILE [--site-origin URL] [--database-id ID] [--purpose deploy|tools|migrations|migrations-preview]');
    process.exit(2);
  }
  const { config, problems } = renderConfig(loadTemplate(), {
    environment, purpose, ...(values['site-origin'] === undefined ? {} : { siteOrigin: values['site-origin'] }),
    ...(values['database-id'] === undefined ? {} : { databaseId: values['database-id'] }),
    ...(values['production-database-id'] === undefined ? {} : { productionDatabaseId: values['production-database-id'] }),
    ...(values['preview-database-id'] === undefined ? {} : { previewDatabaseId: values['preview-database-id'] }),
  });
  if (problems.length > 0) {
    // An earlier rendering must not be mistaken for this one.
    rmSync(values.out, { force: true });
    for (const problem of problems) console.error(`wrangler-config: ${environment}: ${problem}`);
    process.exit(1);
  }
  writeFileSync(values.out, `${JSON.stringify(config, null, 2)}\n`, { mode: 0o644 });
  console.log(`wrangler-config: wrote the ${environment} ${purpose} configuration (${Object.keys(config).length} keys)`);
}
