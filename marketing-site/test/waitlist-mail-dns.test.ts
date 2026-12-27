// The checker of the mail's DNS records (MW.6; plan 11.7, SEC-15), on fixtures only: no test asks a
// real name server. A complete zone passes in both forms the provider uses, and each gap fails.
import assert from 'node:assert/strict';
import { execFileSync } from 'node:child_process';
import { mkdtempSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import path from 'node:path';
import { describe, test } from 'node:test';
import { brand } from '../src/config/site.ts';
import { checkMailDns, collect, Zone, type DnsRecord, type Lookup, type ProviderDomain } from '../tools/waitlist-mail-dns.ts';

const DOMAIN = 'final-domain.dev';
const KEY = `p=${'A'.repeat(200)}`;
const record = (name: string, type: string, value: string): DnsRecord => ({ name, type, value });
const DMARC = `v=DMARC1; p=reject; rua=mailto:reports@${DOMAIN}`;

const common = (): DnsRecord[] => [
  record(`resend._domainkey.updates.${DOMAIN}`, 'TXT', KEY),
  record(`_dmarc.${DOMAIN}`, 'TXT', DMARC),
  record(DOMAIN, 'MX', 'route1.mx.cloudflare.net'), record(DOMAIN, 'MX', 'route2.mx.cloudflare.net'),
  record(DOMAIN, 'TXT', 'v=spf1 include:_spf.mx.cloudflare.net ~all'), record(DOMAIN, 'TXT', 'some-verification=1'),
  record(`www.${DOMAIN}`, 'MX', '.'), record(`www.${DOMAIN}`, 'TXT', '"v=spf1 -all"'),
];
const classic = (): DnsRecord[] => [...common(),
  record(`send.updates.${DOMAIN}`, 'MX', 'feedback-smtp.ap-northeast-1.amazonses.com.'), record(`send.updates.${DOMAIN}`, 'TXT', 'v=spf1 include:amazonses.com ~all')];
const aliases = (): DnsRecord[] => [...common(),
  record(`send.updates.${DOMAIN}`, 'CNAME', 'a.provider-dns.example'), record(`rsend.updates.${DOMAIN}`, 'CNAME', 'b.provider-dns.example')];
const provider = (change: Partial<ProviderDomain> = {}): ProviderDomain => ({
  name: `updates.${DOMAIN}`, status: 'verified', open_tracking: false, click_tracking: false,
  records: [
    { record: 'DKIM', name: 'resend._domainkey.updates', type: 'TXT', value: KEY },
    { record: 'SPF', name: 'send.updates', type: 'MX', value: 'feedback-smtp.ap-northeast-1.amazonses.com', priority: 10 },
    { record: 'SPF', name: 'send.updates', type: 'TXT', value: 'v=spf1 include:amazonses.com ~all' },
  ],
  ...change,
});

const failed = (records: DnsRecord[], options: Parameters<typeof checkMailDns>[2] = {}, domain = DOMAIN) =>
  checkMailDns(domain, new Zone(records), options).filter((check) => check.result === 'FAIL').map((check) => check.check);
/** The complete zone with the records of one name and type replaced. */
const changed = (name: string, type: string, ...values: string[]) => [
  ...classic().filter((entry) => entry.name !== name || entry.type !== type), ...values.map((value) => record(name, type, value)),
];

describe('a complete zone', () => {
  test('givenDnsRecords_whenChecked_thenReceivingNamesHaveMxAndOthersNullMx', () => {
    assert.deepEqual(failed(classic()), []);
    assert.deepEqual(failed(aliases()), []);
    assert.deepEqual(failed(classic(), { provider: provider(), mailboxes: [DOMAIN] }), []);
  });

  test('givenReportsElsewhere_whenChecked_thenThatDomainMustAcceptThemAndTheApexHasNoMailbox', () => {
    const records = [
      ...classic().filter((entry) => entry.name !== DOMAIN && !entry.name.startsWith('_dmarc')),
      record(`_dmarc.${DOMAIN}`, 'TXT', 'v=DMARC1; p=reject; rua=mailto:x@reports.dev'), record(DOMAIN, 'MX', '.'), record(DOMAIN, 'TXT', 'v=spf1 -all'),
    ];
    assert.deepEqual(failed(records), [`${DOMAIN}._report._dmarc.reports.dev: that domain accepts the reports`]);
    assert.deepEqual(failed([...records, record(`${DOMAIN}._report._dmarc.reports.dev`, 'TXT', 'v=DMARC1')]), []);
  });
});

describe('a gap', () => {
  const cases: [string, DnsRecord[], RegExp][] = [
    ['no DKIM key', changed(`resend._domainkey.updates.${DOMAIN}`, 'TXT'), /one DKIM key/],
    ['an empty DKIM key', changed(`resend._domainkey.updates.${DOMAIN}`, 'TXT', 'p='), /one DKIM key/],
    ['no return path', changed(`send.updates.${DOMAIN}`, 'MX'), /the return path/],
    ['no SPF on the return path', changed(`send.updates.${DOMAIN}`, 'TXT'), /the return path/],
    ['no DMARC', changed(`_dmarc.${DOMAIN}`, 'TXT'), /exactly one DMARC record/],
    ['two DMARC records', changed(`_dmarc.${DOMAIN}`, 'TXT', DMARC, DMARC), /exactly one DMARC record/],
    ['a monitoring policy', changed(`_dmarc.${DOMAIN}`, 'TXT', DMARC.replace('reject', 'none')), /policy is reject/],
    ['a weaker policy for subdomains', changed(`_dmarc.${DOMAIN}`, 'TXT', `${DMARC}; sp=none`), /policy is reject/],
    ['strict SPF alignment', changed(`_dmarc.${DOMAIN}`, 'TXT', `${DMARC}; aspf=s`), /relaxed alignment/],
    ['no reports', changed(`_dmarc.${DOMAIN}`, 'TXT', 'v=DMARC1; p=reject'), /reports go to a mailbox/],
    ['a second policy on the sending name', changed(`_dmarc.updates.${DOMAIN}`, 'TXT', 'v=DMARC1; p=none'), /no second policy/],
    ['reports to a name without a mailbox', changed(DOMAIN, 'MX', '.'), /receives mail/],
    ['www without a null MX', changed(`www.${DOMAIN}`, 'MX'), /www\..*null MX/],
    ['www may send', changed(`www.${DOMAIN}`, 'TXT', 'v=spf1 include:amazonses.com ~all'), /www\..*SPF allows no sender/],
    ['the apex may send for the provider', changed(DOMAIN, 'TXT', 'v=spf1 include:amazonses.com -all'), /SPF allows no sender/],
    ['a null MX on the sending name', changed(`updates.${DOMAIN}`, 'MX', '.'), /no null MX/],
  ];
  for (const [name, records, expected] of cases) {
    test(`givenZoneWithAGap_whenChecked_thenFails (${name})`, () => {
      assert.ok(failed(records).some((check) => expected.test(check)), JSON.stringify(failed(records)));
    });
  }

  test('givenMarketingDomainUnderProductDomain_whenChecked_thenFails', () => {
    for (const domain of [brand.domain, `site.${brand.domain}`, 'marketing-site.invalid', 'example.com', 'nodots']) {
      assert.ok(failed([], {}, domain).some((check) => /SEC-15/.test(check)), domain);
    }
  });

  const views: [string, Partial<ProviderDomain>, RegExp][] = [
    ['click tracking', { click_tracking: true }, /tracking are off/], ['open tracking', { open_tracking: true }, /tracking are off/],
    ['no tracking setting shown', { open_tracking: undefined as never }, /tracking are off/],
    ['not verified', { status: 'pending' }, /verified there/], ['another name', { name: DOMAIN }, /verified there/],
    ['another key', { records: provider().records.map((entry) => (entry.record === 'DKIM' ? { ...entry, value: `p=${'B'.repeat(200)}` } : entry)) }, /TXT resend\._domainkey\.updates is published exactly/],
    ['another region', { records: provider().records.map((entry) => (entry.type === 'MX' ? { ...entry, value: 'feedback-smtp.us-east-1.amazonses.com' } : entry)) }, /MX send\.updates is published exactly/],
    ['no record listed', { records: [] }, /records are listed/],
  ];
  for (const [name, change, expected] of views) {
    test(`givenProvidersView_whenItDiffers_thenFails (${name})`, () => {
      const checks = failed(classic(), { provider: provider(change) });
      assert.ok(checks.some((check) => expected.test(check)), JSON.stringify(checks));
    });
  }
});

describe('the lookup and the command', () => {
  test('givenInjectedLookup_whenCollected_thenEveryRecordTheCheckNeeds', async () => {
    const asked: string[] = [];
    const lookup: Lookup = async (name, type) => {
      asked.push(name);
      return classic().filter((entry) => entry.name === name && entry.type === type);
    };
    const zone = await collect(DOMAIN, lookup, { provider: provider() });
    assert.deepEqual(checkMailDns(DOMAIN, zone, { provider: provider() }).filter((check) => check.result === 'FAIL'), []);
    assert.ok(asked.every((name) => name === DOMAIN || name.endsWith(`.${DOMAIN}`)));
  });

  test('givenRecordsFile_whenRun_thenOneLinePerCheckWithoutAnyValue', () => {
    const file = path.join(mkdtempSync(path.join(tmpdir(), 'mail-dns-')), 'records.json');
    const run = (records: DnsRecord[]) => {
      writeFileSync(file, JSON.stringify(records));
      try {
        return { status: 0, out: execFileSync(process.execPath, [path.resolve(import.meta.dirname, '..', 'tools', 'waitlist-mail-dns.ts'), '--domain', DOMAIN, '--records', file], { encoding: 'utf8', stdio: ['ignore', 'pipe', 'pipe'] }) };
      } catch (error) {
        return { status: (error as { status: number }).status, out: String((error as { stdout: string }).stdout) };
      }
    };
    const good = run(classic());
    assert.equal(good.status, 0);
    assert.match(good.out.trim().split('\n').at(-1)!, /"failed":0/);
    assert.ok(!good.out.includes('mailto:') && !good.out.includes('AAAA'));
    assert.equal(run(common()).status, 1);
  });
});
