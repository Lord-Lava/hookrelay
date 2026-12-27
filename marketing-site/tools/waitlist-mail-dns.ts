// The DNS records that real waitlist mail needs (MW.6; plan 11.7, SEC-15), checked before the first mail
// and after every change: the mail provider's DKIM and return-path records on updates.<domain>, a DMARC
// policy of reject with reports, no sending from any other name, and mailboxes only where one is read.
//   --records FILE   checks given records, a JSON array of {name, type, value, priority?} (tests, a zone export);
//   --resolve        asks the public DNS, read-only; the maintainer runs it once the domain exists;
//   --provider FILE  the domain as the provider shows it (the JSON of its "Retrieve domain" answer): each
//                    of its records must be published exactly, and open and click tracking must be off;
//   --mailbox NAME   a name that receives mail (the reply address's domain); may be given more than once.
// It never calls the mail provider, changes nothing, and prints one line per check without a record's
// value. Documentation read 2026-12-27: resend.com/docs/add-a-domain, /dashboard/domains/dmarc,
// /dashboard/domains/custom-return-path and /knowledge-base/what-if-my-domain-is-not-verified; RFC 7489
// (DMARC, external reports in section 7.1), RFC 7505 (null MX).
// Usage: node tools/waitlist-mail-dns.ts --domain DOMAIN (--records FILE | --resolve) [--provider FILE] [--mailbox NAME]...
import { Resolver } from 'node:dns/promises';
import { readFileSync } from 'node:fs';
import { parseArgs } from 'node:util';
import { brand } from '../src/config/site.ts';
import { main, ToolError } from './waitlist/lib.ts';

export interface DnsRecord { name: string; type: string; value: string; priority?: number }
export interface ProviderDomain {
  name: string;
  status?: string;
  open_tracking?: boolean;
  click_tracking?: boolean;
  records: { record: string; name: string; type: string; value: string; priority?: number }[];
}
export interface DnsCheck { check: string; result: 'PASS' | 'FAIL'; detail?: string }

const clean = (name: string): string => name.trim().toLowerCase().replace(/\.$/, '');
/** A record's value for comparison: host names without case and final dot, texts without the quotes of a zone file. */
const canonical = (type: string, value: string): string => (type === 'TXT' ? value.trim().replace(/^"|"$/g, '').replace(/"\s+"/g, '') : clean(value));

export class Zone {
  private readonly records: DnsRecord[];

  constructor(records: readonly DnsRecord[]) {
    this.records = records.map((record) => ({ ...record, name: clean(record.name), type: record.type.toUpperCase(), value: canonical(record.type.toUpperCase(), record.value) }));
  }

  values(name: string, type: string): string[] {
    return this.records.filter((record) => record.name === clean(name) && record.type === type).map((record) => record.value);
  }

  /** `null` for a null MX (RFC 7505: one MX with the root as its host), otherwise the mail hosts. */
  mail(name: string): string[] | null {
    const hosts = this.values(name, 'MX');
    return hosts.length === 1 && hosts[0] === '' ? null : hosts;
  }
}

/** The tags of a DMARC record, or null when it is not one. */
function dmarcTags(text: string): Map<string, string> | null {
  if (!/^v=DMARC1\s*(?:;|$)/.test(text)) return null;
  return new Map(text.split(';').map((tag) => tag.trim()).filter(Boolean).map((tag) => {
    const [name, ...value] = tag.split('=');
    return [name!.trim().toLowerCase(), value.join('=').trim()] as [string, string];
  }));
}

const under = (name: string, domain: string): boolean => name === domain || name.endsWith(`.${domain}`);

/** The domains of the DMARC reports' mailboxes. */
export function reportDomains(zone: Zone, domain: string): string[] {
  const rua = zone.values(`_dmarc.${domain}`, 'TXT').map(dmarcTags).find((tags) => tags !== null)?.get('rua') ?? '';
  return rua.split(',').flatMap((uri) => /^mailto:[^@\s]+@([^@!\s]+)(?:!\d+[kmgt]?)?$/i.exec(uri.trim())?.[1]?.toLowerCase() ?? []);
}

export function checkMailDns(domainName: string, zone: Zone, options: { provider?: ProviderDomain; mailboxes?: readonly string[] } = {}): DnsCheck[] {
  const domain = clean(domainName);
  const sending = `updates.${domain}`;
  const checks: DnsCheck[] = [];
  const check = (name: string, ok: boolean, detail?: string) => checks.push({ check: name, result: ok ? 'PASS' : 'FAIL', ...(ok || detail === undefined ? {} : { detail }) });

  check('the domain is a real one of its own, not under the product\'s domain (SEC-15)',
    /^(?:[a-z0-9](?:[a-z0-9-]*[a-z0-9])?\.)+[a-z]{2,}$/.test(domain) && !/(?:^|\.)(?:example|test|invalid|localhost)(?:\.(?:com|net|org))?$/.test(domain) && !under(domain, brand.domain));

  // ==================== the provider's records on the sending name ====================
  const { provider } = options;
  if (provider === undefined) {
    const dkim = `resend._domainkey.${sending}`;
    check(`${dkim}: one DKIM key`, zone.values(dkim, 'TXT').filter((value) => /(?:^|;)\s*p=[A-Za-z0-9+/=]{100,}/.test(value)).length === 1 || zone.values(dkim, 'CNAME').length === 1);
    // Domains added before August 2026 have an MX and an SPF text, newer ones two CNAMEs.
    const path = `send.${sending}`;
    const classic = zone.values(path, 'MX').length === 1 && /^feedback-smtp\.[a-z0-9-]+\.amazonses\.com$/.test(zone.values(path, 'MX')[0]!)
      && zone.values(path, 'TXT').filter((value) => /^v=spf1 .*\binclude:amazonses\.com\b.*[~-]all$/.test(value)).length === 1;
    const aliases = zone.values(path, 'CNAME').length === 1 && zone.values(`rsend.${sending}`, 'CNAME').length === 1;
    check(`${path}: the return path (MX and SPF, or both CNAMEs)`, classic || aliases);
  } else {
    check('provider: the sending name is updates.<domain>, verified there', clean(provider.name) === sending && provider.status === 'verified', `status ${provider.status ?? 'unknown'}`);
    check('provider: open and click tracking are off (PRIV-6)', provider.open_tracking === false && provider.click_tracking === false);
    const needed = provider.records.filter((record) => record.record === 'DKIM' || record.record === 'SPF');
    check('provider: its DKIM and return-path records are listed', needed.some((record) => record.record === 'DKIM') && needed.filter((record) => record.record === 'SPF').length >= 2);
    for (const record of needed) {
      // The provider names a record relative to the registered domain or to the sending name.
      const names = [`${record.name}.${domain}`, `${record.name}.${sending}`, record.name].map(clean).filter((name) => under(name, sending));
      const type = record.type.toUpperCase();
      check(`provider: ${type} ${clean(record.name)} is published exactly`, names.some((name) => {
        const values = zone.values(name, type);
        return values.includes(canonical(type, record.value)) && (type === 'TXT' || values.length === 1);
      }));
    }
  }
  // A name that appears in From must not say that it takes no mail: receivers may refuse it (RFC 7505, section 4.2).
  check(`${sending}: no null MX`, zone.mail(sending) !== null);

  // ==================== DMARC ====================
  const policies = zone.values(`_dmarc.${domain}`, 'TXT').map(dmarcTags).filter((tags) => tags !== null);
  const [tags] = policies;
  check(`_dmarc.${domain}: exactly one DMARC record`, policies.length === 1, `${policies.length} found`);
  check('DMARC: the policy is reject, for subdomains and all mail', tags?.get('p') === 'reject' && ['reject', undefined].includes(tags.get('sp')) && ['100', undefined].includes(tags.get('pct')));
  check('DMARC: relaxed alignment (the return path is a subdomain)', tags !== undefined && ['r', undefined].includes(tags.get('adkim')) && ['r', undefined].includes(tags.get('aspf')));
  check(`_dmarc.${sending}: no second policy`, zone.values(`_dmarc.${sending}`, 'TXT').every((value) => dmarcTags(value) === null));
  const reports = reportDomains(zone, domain);
  check('DMARC: reports go to a mailbox', reports.length > 0);
  for (const target of new Set(reports.filter((name) => !under(name, domain)))) {
    check(`${domain}._report._dmarc.${target}: that domain accepts the reports`, zone.values(`${domain}._report._dmarc.${target}`, 'TXT').some((value) => dmarcTags(value) !== null));
  }

  // ==================== the other names: no sending, and mail only where a mailbox is read ====================
  const receiving = new Set([...(options.mailboxes ?? []).map(clean), ...reports].filter((name) => under(name, domain)));
  for (const name of receiving) check(`${name}: receives mail (it has a mailbox)`, (zone.mail(name) ?? []).length > 0);
  for (const name of [domain, `www.${domain}`]) {
    if (!receiving.has(name)) check(`${name}: null MX (no mailbox)`, zone.mail(name) === null);
    const spf = zone.values(name, 'TXT').filter((value) => /^v=spf1(?:\s|$)/i.test(value));
    // Cloudflare Email Routing needs its own SPF text on a name that it receives for.
    check(`${name}: SPF allows no sender`, spf.length === 1 && (spf[0] === 'v=spf1 -all' || (receiving.has(name) && /^v=spf1 include:_spf\.mx\.cloudflare\.net [~-]all$/.test(spf[0]!))));
  }
  return checks;
}

export type Lookup = (name: string, type: 'TXT' | 'MX' | 'CNAME') => Promise<DnsRecord[]>;

/** The public answer for one name; an absent record is an empty list, any other failure is thrown (not verified). */
function publicLookup(): Lookup {
  const resolver = new Resolver({ timeout: 5000, tries: 2 });
  return async (name, type) => {
    try {
      if (type === 'TXT') return (await resolver.resolveTxt(name)).map((parts) => ({ name, type, value: parts.join('') }));
      if (type === 'MX') return (await resolver.resolveMx(name)).map((record) => ({ name, type, value: record.exchange, priority: record.priority }));
      return (await resolver.resolveCname(name)).map((value) => ({ name, type, value }));
    } catch (error) {
      if (['ENODATA', 'ENOTFOUND'].includes(String((error as NodeJS.ErrnoException).code))) return [];
      throw new ToolError(`the DNS question ${type} ${name} was not answered: not verified, try again`);
    }
  };
}

/** Every record the check reads, from `lookup`. */
export async function collect(domainName: string, lookup: Lookup, options: { provider?: ProviderDomain; mailboxes?: readonly string[] } = {}): Promise<Zone> {
  const domain = clean(domainName);
  const sending = `updates.${domain}`;
  const own = (options.provider?.records ?? []).flatMap((record) => [`${record.name}.${domain}`, `${record.name}.${sending}`, record.name]).map(clean).filter((name) => under(name, sending));
  const names = new Set([domain, `www.${domain}`, sending, `resend._domainkey.${sending}`, `send.${sending}`, `rsend.${sending}`, `_dmarc.${domain}`, `_dmarc.${sending}`, ...own, ...(options.mailboxes ?? []).map(clean)]);
  const records: DnsRecord[] = [];
  const ask = async (name: string) => {
    for (const type of ['CNAME', 'TXT', 'MX'] as const) records.push(...await lookup(name, type));
  };
  for (const name of names) await ask(name);
  for (const target of new Set(reportDomains(new Zone(records), domain))) {
    if (under(target, domain)) {
      if (!names.has(target)) await ask(target);
    } else {
      records.push(...await lookup(`${domain}._report._dmarc.${target}`, 'TXT'));
    }
  }
  return new Zone(records);
}

if (import.meta.main) {
  await main(async () => {
    const { values } = parseArgs({ options: {
      domain: { type: 'string' }, records: { type: 'string' }, resolve: { type: 'boolean', default: false }, provider: { type: 'string' }, mailbox: { type: 'string', multiple: true },
    } });
    if (values.domain === undefined || (values.records === undefined) === !values.resolve) throw new ToolError('--domain and exactly one of --records FILE and --resolve are required');
    const options = {
      ...(values.provider === undefined ? {} : { provider: JSON.parse(readFileSync(values.provider, 'utf8')) as ProviderDomain }),
      ...(values.mailbox === undefined ? {} : { mailboxes: values.mailbox }),
    };
    const zone = values.records === undefined ? await collect(values.domain, publicLookup(), options) : new Zone(JSON.parse(readFileSync(values.records, 'utf8')) as DnsRecord[]);
    const checks = checkMailDns(values.domain, zone, options);
    for (const result of checks) console.log(JSON.stringify(result));
    const failed = checks.filter((result) => result.result === 'FAIL').length;
    console.log(JSON.stringify({ domain: clean(values.domain), checks: checks.length, failed }));
    if (failed > 0) throw new ToolError('the DNS records are not ready for real mail');
  });
}
