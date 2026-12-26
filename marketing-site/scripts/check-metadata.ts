// The site's metadata over the build (maintainer review F05; plan 6.2, 12.2 and MW-D22):
// - /.well-known/security.txt (RFC 9116): Contact and Expires present, the contact an https URL of
//   the site, Expires not passed and at most a year after the file's review date (a warning within
//   30 days of expiry), Canonical at the site.
// - The site's origin is not under the product's domain (SEC-15).
// - Open Graph: every page names its title, description, URL, image and image size and alt text;
//   the image is a PNG of the site at the stated size (1200 x 630).
// - JSON-LD: valid JSON, schema.org context, only Organization, WebSite and BreadcrumbList (with
//   ListItem), every URL on the site's origin and every other string a registered one, and nothing
//   the forbidden list refuses.
// - Every form is a preview that cannot send anything (method="dialog", no action) until MW.4.
// - robots.txt allows crawling and names no sitemap while indexing is off. The noindex robots meta of
//   every page and the X-Robots-Tag of _headers agree with indexing.marketing of src/config/site.ts:
//   both present while it is off, neither while it is on (scripts/serve.ts tests apply _headers).
// - With --deployment (`npm run check:deployment`, for the deploy workflow): the origin and the
//   security.txt contact are real, not the local placeholders, and the contact is approved
//   (decisions 168 and 173).
// Usage (from marketing-site/, after the build): node scripts/check-metadata.ts [--dist dist] [--deployment]
import { readFileSync } from 'node:fs';
import path from 'node:path';
import { parseArgs } from 'node:util';
import { distFiles, distPages, report } from './lib/dist.ts';
import { forbiddenIn } from './lib/forbidden.ts';
import { decode } from './lib/text.ts';

const DAY = 24 * 60 * 60 * 1000;

/**
 * security.txt problems. An expired file or an Expires more than a year after the reviewed date
 * fails; an expiry within 30 days only warns (a required check must not start failing on a date
 * while the file is still valid), and `warnings` collects that notice.
 */
export function securityTxtProblems(text: string, origin: string, today: Date, reviewed?: string, warnings: string[] = []): string[] {
  const problems: string[] = [];
  const fields = new Map<string, string[]>();
  for (const line of text.split('\n')) {
    const match = /^([A-Za-z-]+):\s*(.+)$/.exec(line.trim());
    if (match) fields.set(match[1]!.toLowerCase(), [...(fields.get(match[1]!.toLowerCase()) ?? []), match[2]!.trim()]);
  }
  const contacts = fields.get('contact') ?? [];
  if (contacts.length === 0) problems.push('security.txt: no Contact');
  for (const contact of contacts) {
    if (!contact.startsWith(`${origin}/`)) problems.push(`security.txt: Contact ${contact} is not an https URL of the site`);
  }
  const expires = fields.get('expires') ?? [];
  if (expires.length !== 1) problems.push('security.txt: exactly one Expires is required');
  else {
    const time = Date.parse(expires[0]!);
    const base = reviewed === undefined ? today.getTime() : Date.parse(reviewed);
    if (Number.isNaN(time)) problems.push(`security.txt: Expires ${expires[0]} is not a date`);
    else if (time <= today.getTime()) problems.push(`security.txt: Expires ${expires[0]} has passed; renew the file`);
    else if (time > base + 365 * DAY) problems.push(`security.txt: Expires ${expires[0]} is more than a year after its review (RFC 9116)`);
    else if (time < today.getTime() + 30 * DAY) warnings.push(`security.txt: Expires ${expires[0]} is less than 30 days away; renew it`);
  }
  for (const canonical of fields.get('canonical') ?? []) {
    if (canonical !== `${origin}/.well-known/security.txt`) problems.push(`security.txt: Canonical ${canonical} is not this file`);
  }
  return problems;
}

function metaContent(html: string, property: string): string | null {
  const escaped = property.replace(/[.*+?^${}()|[\]\\]/g, '\\$&');
  const match = new RegExp(`<meta\\s+(?:property|name)="${escaped}"\\s+content="([^"]*)"`, 'i').exec(html);
  return match ? decode(match[1] ?? '') : null;
}

const OG_REQUIRED = ['og:title', 'og:description', 'og:url', 'og:image', 'og:image:width', 'og:image:height', 'og:image:alt'];

/** PNG width and height from the IHDR chunk, or null when the bytes are not a PNG. */
function pngSize(bytes: Buffer): { width: number; height: number } | null {
  if (bytes.length < 24 || bytes.readUInt32BE(0) !== 0x89504e47) return null;
  return { width: bytes.readUInt32BE(16), height: bytes.readUInt32BE(20) };
}

export function openGraphProblems(pages: Record<string, string>, images: Readonly<Record<string, Buffer>>, origin: string): string[] {
  const problems: string[] = [];
  for (const [page, html] of Object.entries(pages)) {
    const values = new Map(OG_REQUIRED.map((property) => [property, metaContent(html, property)]));
    for (const [property, value] of values) if (value === null || value === '') problems.push(`${page}: no ${property}`);
    const image = values.get('og:image');
    if (!image) continue;
    if (!image.startsWith(`${origin}/`)) {
      problems.push(`${page}: og:image ${image} is not on the site`);
      continue;
    }
    const bytes = images[image.slice(origin.length)];
    const size = bytes ? pngSize(bytes) : null;
    if (size === null) problems.push(`${page}: og:image ${image} is not a PNG of the build`);
    else if (String(size.width) !== values.get('og:image:width') || String(size.height) !== values.get('og:image:height')) {
      problems.push(`${page}: og:image is ${size.width} x ${size.height}, not the stated size`);
    }
    else if (size.width !== 1200 || size.height !== 630) problems.push(`${page}: og:image is not 1200 x 630`);
  }
  return problems;
}

const JSON_LD_TYPES = new Set(['Organization', 'WebSite', 'BreadcrumbList', 'ListItem']);
const JSON_LD_KEYS = new Set(['@context', '@type', 'name', 'url', 'inLanguage', 'itemListElement', 'position', 'item']);

export function jsonLdProblems(pages: Record<string, string>, origin: string, registry: readonly string[]): string[] {
  const problems: string[] = [];
  const known = new Set(registry);
  const visit = (page: string, value: unknown, key: string): void => {
    if (Array.isArray(value)) {
      for (const item of value) visit(page, item, key);
      return;
    }
    if (value !== null && typeof value === 'object') {
      for (const [name, child] of Object.entries(value as Record<string, unknown>)) {
        if (!JSON_LD_KEYS.has(name)) problems.push(`${page}: JSON-LD property ${name} is not allowed`);
        visit(page, child, name);
      }
      return;
    }
    if (typeof value === 'number') return;
    if (typeof value !== 'string') {
      problems.push(`${page}: JSON-LD ${key} has an unexpected value`);
      return;
    }
    if (key === '@context') {
      if (value !== 'https://schema.org') problems.push(`${page}: JSON-LD @context ${value}`);
    } else if (key === '@type') {
      if (!JSON_LD_TYPES.has(value)) problems.push(`${page}: JSON-LD type ${value} is not one of ${[...JSON_LD_TYPES].join(', ')}`);
    } else if (key === 'url' || key === 'item') {
      if (!value.startsWith(`${origin}/`)) problems.push(`${page}: JSON-LD ${key} ${value} is not on the site`);
    } else if (key === 'inLanguage') {
      if (value !== 'en') problems.push(`${page}: JSON-LD inLanguage ${value}`);
    } else if (!known.has(value)) {
      problems.push(`${page}: JSON-LD ${key} "${value}" is not a registered string`);
    }
    for (const hit of forbiddenIn(value)) problems.push(`${page}: JSON-LD forbidden (${hit.why}) "${hit.match}"`);
  };
  for (const [page, html] of Object.entries(pages)) {
    for (const match of html.matchAll(/<script type="application\/ld\+json">([\s\S]*?)<\/script>/g)) {
      try {
        visit(page, JSON.parse(match[1] ?? ''), '');
      } catch {
        problems.push(`${page}: JSON-LD is not valid JSON`);
      }
    }
  }
  return problems;
}

/** The site's origin must not be the product's domain or under it (plan SEC-15). */
export function originProblems(origin: string, productDomain: string): string[] {
  const host = new URL(origin).hostname.toLowerCase();
  const domain = productDomain.toLowerCase();
  return host === domain || host.endsWith(`.${domain}`) ? [`site origin ${origin} is under the product's domain ${productDomain}`] : [];
}

/**
 * Host names a deployed site can never have: names reserved for documentation, tests and private
 * networks (RFC 2606, RFC 6761, RFC 6762, RFC 8375) and the internal suffix. IP literals are refused
 * separately.
 */
const RESERVED_HOST = /(?:^|\.)(?:invalid|test|example|localhost|local|internal|home\.arpa)$|(?:^|\.)example\.(?:com|net|org)$/;

function hostProblem(host: string): string | null {
  const name = host.toLowerCase().replace(/\.$/, '');
  if (name === '' || name.startsWith('[') || /^\d{1,3}(?:\.\d{1,3}){3}$/.test(name)) return 'an IP literal or no host';
  if (!name.includes('.')) return 'a single-label name';
  return RESERVED_HOST.test(name) ? 'a reserved name' : null;
}

/**
 * Before any preview or public deployment (decisions 168 and 173): the origin must be a real HTTPS
 * origin, not the local placeholder; the security.txt contact must be a real HTTPS page or mailbox;
 * and the maintainer must have approved the contact (MW-Q29; `securityTxt.contactApproved`). Local
 * builds keep the placeholder; `npm run check:deployment` is the deploy workflow's gate (MW.5).
 */
export function deploymentProblems(origin: string, contact: string, contactApproved: boolean): string[] {
  const problems: string[] = [];
  const site = new URL(origin);
  const siteHost = hostProblem(site.hostname);
  if (site.protocol !== 'https:' || site.username !== '' || site.password !== '' || siteHost !== null) {
    problems.push(`site origin ${origin} is a placeholder, not HTTPS or carries credentials: set the final origin in brand/brand.json (marketing.origin)`);
  }
  const reach = new URL(contact);
  let hosts: string[];
  try {
    hosts = reach.protocol === 'mailto:'
      ? decodeURIComponent(reach.pathname).split(',').map((address) => (address.includes('@') ? address.trim().split('@').at(-1) ?? '' : ''))
      : [reach.hostname];
  } catch {
    hosts = [''];
  }
  const credentials = reach.protocol === 'https:' && (reach.username !== '' || reach.password !== '');
  if (!['https:', 'mailto:'].includes(reach.protocol) || credentials || hosts.some((host) => hostProblem(host) !== null)) {
    problems.push(`security.txt contact ${contact} is a placeholder: set the approved contact in src/config/site.ts`);
  }
  if (!contactApproved) problems.push('the security.txt contact is not approved yet (MW-Q29): set securityTxt.contactApproved after the decision');
  return problems;
}

/** Until MW.4, every form is a preview that cannot send anything: method="dialog" and no action. */
export function formProblems(pages: Record<string, string>): string[] {
  const problems: string[] = [];
  for (const [page, html] of Object.entries(pages)) {
    for (const match of html.matchAll(/<form\b[^>]*>/gi)) {
      if (!/\smethod="dialog"/i.test(match[0])) problems.push(`${page}: a form without method="dialog" could send what is typed into it`);
      if (/\saction=/i.test(match[0])) problems.push(`${page}: a form with an action`);
    }
    // A submitter can override the form's method or action.
    const overrides = html.match(/<(?:button|input)\b[^>]*\s(?:formaction|formmethod)=[^>]*>/gi) ?? [];
    for (let index = 0; index < overrides.length; index += 1) problems.push(`${page}: a submitter with formaction or formmethod`);
  }
  return problems;
}

export function robotsProblems(robots: string, indexable: boolean): string[] {
  const problems: string[] = [];
  if (!/^User-agent: \*$/m.test(robots) || /^Disallow:\s*\/\s*$/m.test(robots) || !/^Allow: \/$/m.test(robots)) {
    problems.push('robots.txt: crawling must be allowed (User-agent: *, Allow: /)');
  }
  if (!indexable && /^Sitemap:/im.test(robots)) problems.push('robots.txt: no sitemap while indexing is off');
  return problems;
}

/** The path rules of a _headers file that set an X-Robots-Tag with noindex, with the header's value. */
function noindexHeaderRules(headers: string): { rule: string; value: string }[] {
  const rules: { rule: string; value: string }[] = [];
  let rule: string | null = null;
  for (const line of headers.split('\n')) {
    if (line.trim() === '' || line.trimStart().startsWith('#')) continue;
    if (!/^\s/.test(line)) {
      rule = line.trim();
      continue;
    }
    const header = /^\s+X-Robots-Tag:\s*(.*?)\s*$/i.exec(line);
    if (rule !== null && header !== null && /\bnoindex\b/i.test(header[1]!)) rules.push({ rule, value: header[1]! });
  }
  return rules;
}

/**
 * The indexing state of a build agrees with indexing.marketing (MW-D22; MW-Q30 publishes llms.txt
 * only while the site is indexed): while it is off, every page carries the noindex robots meta and
 * the /* rule of _headers sets X-Robots-Tag: noindex; while it is on, no page and no rule says
 * noindex. src/layouts/Base.astro writes the meta from the flag; public/_headers is static, so this
 * check is what keeps it in step. `headers` is null when the build has no _headers file.
 */
export function indexingProblems(indexable: boolean, pages: Record<string, string>, headers: string | null): string[] {
  const problems: string[] = [];
  for (const [page, html] of Object.entries(pages)) {
    const noindex = /<meta name="robots" content="[^"]*\bnoindex\b[^"]*"/i.test(html);
    if (!indexable && !/<meta name="robots" content="noindex, nofollow"/.test(html)) problems.push(`${page}: no noindex robots meta`);
    if (indexable && noindex) problems.push(`${page}: noindex robots meta although indexing is on`);
  }
  const rules = headers === null ? [] : noindexHeaderRules(headers);
  if (!indexable) {
    if (headers === null) problems.push('no _headers file (it sets X-Robots-Tag: noindex while indexing is off)');
    else if (!rules.some((entry) => entry.rule === '/*' && entry.value === 'noindex, nofollow')) problems.push('_headers: /* sets no X-Robots-Tag: noindex, nofollow while indexing is off');
  } else {
    for (const entry of rules) problems.push(`_headers: ${entry.rule} sets X-Robots-Tag: ${entry.value} although indexing is on`);
  }
  return problems;
}

/** The build's _headers file, or null without one. */
export function readHeaders(root: string): string | null {
  try {
    return readFileSync(path.join(root, '_headers'), 'utf8');
  } catch {
    return null;
  }
}

if (import.meta.main) {
  const { values } = parseArgs({ options: { dist: { type: 'string', default: 'dist' }, deployment: { type: 'boolean', default: false } } });
  const root = path.resolve(values.dist);
  const { brand, indexing, securityTxt } = await import('../src/config/site.ts');
  // The origin the build named (MARKETING_SITE_ORIGIN for a preview deployment, MW.5), and its contact.
  const { metadataOrigin: siteOrigin, securityContact } = await import('../src/config/deployment.ts');
  const { registryStrings } = await import('./registry.ts');
  const pages = distPages(root);
  // Read without a separate existence check (no check-then-use race).
  let security: string | null;
  try {
    security = readFileSync(path.join(root, '.well-known', 'security.txt'), 'utf8');
  } catch {
    security = null;
  }
  const warnings: string[] = [];
  const images = Object.fromEntries(distFiles(root).filter((file) => file.endsWith('.png')).map((file) => [file, readFileSync(path.join(root, file))]));
  process.exitCode = report('check-metadata', [
    ...(security !== null ? securityTxtProblems(security, siteOrigin, new Date(), securityTxt.reviewed, warnings) : ['no /.well-known/security.txt']),
    ...originProblems(siteOrigin, brand.domain),
    ...openGraphProblems(pages, images, siteOrigin),
    ...jsonLdProblems(pages, siteOrigin, registryStrings()),
    ...robotsProblems(readFileSync(path.join(root, 'robots.txt'), 'utf8'), indexing.marketing),
    ...indexingProblems(indexing.marketing, pages, readHeaders(root)),
    ...formProblems(pages),
    ...(values.deployment ? deploymentProblems(siteOrigin, securityContact, securityTxt.contactApproved) : []),
  ]);
  // A GitHub Actions annotation, so the notice is visible on the run's summary, not only in its log.
  for (const warning of warnings) console.warn(process.env.GITHUB_ACTIONS === 'true' ? `::warning::${warning}` : `check-metadata: warning: ${warning}`);
}
