// scripts/check-metadata.ts: security.txt (RFC 9116), Open Graph tags and image, JSON-LD types and
// strings, robots.txt and the noindex meta (maintainer review F05; plan 6.2, MW-D22).
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { test } from 'node:test';
import {
  deploymentProblems, formProblems, indexingProblems, jsonLdProblems, openGraphProblems, originProblems, robotsProblems, securityTxtProblems,
} from '../scripts/check-metadata.ts';
import { indexing, securityTxt as siteSecurityTxt, siteOrigin } from '../src/config/site.ts';

const origin = 'https://example.dev';
const today = new Date('2026-12-15T00:00:00Z');
const securityTxt = (expires: string, contact = `${origin}/security/#reporting`): string =>
  `Contact: ${contact}\nExpires: ${expires}\nPreferred-Languages: en\nCanonical: ${origin}/.well-known/security.txt\n`;

// ==================== SECURITY.TXT TESTS ====================

test('givenSecurityTxtWithContactAndExpiryWithinAYearOfReview_whenChecked_thenPasses', () => {
  assert.deepEqual(securityTxtProblems(securityTxt('2027-06-15T00:00:00.000Z'), origin, today, '2026-12-15'), []);
});

test('givenSecurityTxtExpiredOrBeyondAYearOrMissingFields_whenChecked_thenFails', () => {
  assert.equal(securityTxtProblems(securityTxt('2026-12-01T00:00:00.000Z'), origin, today, '2026-06-01').length, 1);
  assert.equal(securityTxtProblems(securityTxt('2028-01-01T00:00:00.000Z'), origin, today, '2026-12-15').length, 1);
  assert.equal(securityTxtProblems('Expires: 2027-06-15T00:00:00.000Z\n', origin, today, '2026-12-15').length > 0, true);
  assert.equal(securityTxtProblems(securityTxt('2027-06-15T00:00:00.000Z', 'http://example.dev/x'), origin, today, '2026-12-15').length > 0, true);
});

test('givenSecurityTxtExpiringWithinThirtyDays_whenChecked_thenOnlyWarns', () => {
  // A required check must not start failing on a calendar date while the file is still valid.
  const warnings: string[] = [];
  assert.deepEqual(securityTxtProblems(securityTxt('2026-12-31T00:00:00.000Z'), origin, today, '2026-06-01', warnings), []);
  assert.equal(warnings.length, 1);
});

test('givenMarketingDomainUnderProductDomain_whenChecked_thenFails', () => {
  assert.equal(originProblems('https://product.example', 'product.example').length, 1);
  assert.equal(originProblems('https://www.product.example', 'product.example').length, 1);
  assert.deepEqual(originProblems('https://marketing-site.invalid', 'product.example'), []);
});

// ==================== OPEN GRAPH TESTS ====================

const meta = (image: string, extra = ''): string => `<meta property="og:title" content="T"><meta property="og:description" content="D">`
  + `<meta property="og:image" content="${image}"><meta property="og:image:width" content="1200"><meta property="og:image:height" content="630">`
  + `<meta property="og:image:alt" content="A"><meta property="og:url" content="${origin}/">${extra}`;
const png = (width: number, height: number): Buffer => {
  const bytes = Buffer.alloc(24);
  Buffer.from([0x89, 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a]).copy(bytes);
  bytes.writeUInt32BE(width, 16);
  bytes.writeUInt32BE(height, 20);
  return bytes;
};

test('givenPageWithOpenGraphTagsAndAnImageOfTheRightSize_whenChecked_thenPasses', () => {
  assert.deepEqual(openGraphProblems({ '/index.html': meta(`${origin}/og/default.png`) }, { '/og/default.png': png(1200, 630) }, origin), []);
});

test('givenMissingTagForeignImageOrWrongImageSize_whenChecked_thenFails', () => {
  assert.equal(openGraphProblems({ '/index.html': '<meta property="og:title" content="T">' }, {}, origin).length > 0, true);
  assert.equal(openGraphProblems({ '/index.html': meta('https://cdn.example.org/x.png') }, {}, origin).length > 0, true);
  assert.equal(openGraphProblems({ '/index.html': meta(`${origin}/og/default.png`) }, { '/og/default.png': png(800, 600) }, origin).length > 0, true);
});

// ==================== JSON-LD TESTS ====================

const ld = (data: unknown): string => `<script type="application/ld+json">${JSON.stringify(data)}</script>`;
const registry = ['ProductName', 'Security'];

test('givenOrganizationWebSiteAndBreadcrumbs_whenChecked_thenPasses', () => {
  const html = ld([{ '@context': 'https://schema.org', '@type': 'Organization', name: 'ProductName', url: `${origin}/` },
    { '@context': 'https://schema.org', '@type': 'BreadcrumbList', itemListElement: [{ '@type': 'ListItem', position: 1, name: 'Security', item: `${origin}/security/` }] }]);
  assert.deepEqual(jsonLdProblems({ '/a.html': html }, origin, registry), []);
});

test('givenForbiddenJsonLdType_whenBuilt_thenFails', () => {
  for (const type of ['Product', 'SoftwareApplication', 'Review', 'AggregateRating', 'Offer', 'FAQPage']) {
    assert.equal(jsonLdProblems({ '/a.html': ld({ '@context': 'https://schema.org', '@type': type, name: 'ProductName' }) }, origin, registry).length > 0, true, type);
  }
});

test('givenUnregisteredStringForeignUrlOrInvalidJson_whenChecked_thenFails', () => {
  assert.equal(jsonLdProblems({ '/a.html': ld({ '@context': 'https://schema.org', '@type': 'Organization', name: 'Trusted by 500 teams' }) }, origin, registry).length > 0, true);
  assert.equal(jsonLdProblems({ '/a.html': ld({ '@context': 'https://schema.org', '@type': 'Organization', name: 'ProductName', url: 'https://other.example/' }) }, origin, registry).length > 0, true);
  assert.equal(jsonLdProblems({ '/a.html': '<script type="application/ld+json">{not json</script>' }, origin, registry).length > 0, true);
});

// ==================== ROBOTS TESTS ====================

test('givenRobotsTxt_whenChecked_thenCrawlingIsAllowedAndNoSitemapIsNamedWhileIndexingIsOff', () => {
  assert.deepEqual(robotsProblems('User-agent: *\nAllow: /\n', false), []);
  assert.equal(robotsProblems('User-agent: *\nDisallow: /\n', false).length > 0, true);
  assert.equal(robotsProblems('User-agent: *\nAllow: /\nSitemap: https://example.dev/sitemap.xml\n', false).length > 0, true);
});

// ==================== INDEXING STATE TESTS ====================

const NOINDEX_META = '<meta name="robots" content="noindex, nofollow">';
const NOINDEX_HEADERS = '# Response headers.\n/*\n  X-Content-Type-Options: nosniff\n  X-Robots-Tag: noindex, nofollow\n\n/_astro/*\n  Cache-Control: immutable\n';
const INDEXABLE_HEADERS = '/*\n  X-Content-Type-Options: nosniff\n\n/_astro/*\n  Cache-Control: immutable\n';

test('givenIndexingOff_whenEveryPageAndTheHeadersSayNoindex_thenNoProblem', () => {
  // Then
  assert.deepEqual(indexingProblems(false, { '/index.html': NOINDEX_META }, NOINDEX_HEADERS), []);
});

test('givenIndexingOff_whenAPageOrTheHeadersLackNoindex_thenRefused', () => {
  // Then
  assert.match(indexingProblems(false, { '/index.html': '<title>x</title>' }, NOINDEX_HEADERS).join('\n'), /\/index\.html: no noindex robots meta/);
  assert.match(indexingProblems(false, { '/index.html': NOINDEX_META }, INDEXABLE_HEADERS).join('\n'), /_headers: \/\* sets no X-Robots-Tag: noindex/);
  assert.match(indexingProblems(false, { '/index.html': NOINDEX_META }, null).join('\n'), /no _headers/);
});

test('givenIndexingOn_whenAPageOrTheHeadersStillSayNoindex_thenRefused', () => {
  // Given: indexing.marketing is true, so llms.txt is published (MW-Q30: only while the site is indexed)
  const pages = { '/index.html': '<title>x</title>', '/faq/index.html': NOINDEX_META };

  // When
  const problems = indexingProblems(true, pages, NOINDEX_HEADERS).join('\n');

  // Then
  assert.match(problems, /\/faq\/index\.html: noindex robots meta although indexing is on/);
  assert.match(problems, /_headers: \/\* sets X-Robots-Tag: noindex, nofollow although indexing is on/);
  assert.doesNotMatch(problems, /^\/index\.html:/m);
});

test('givenIndexingOn_whenNoPageOrHeaderSaysNoindex_thenNoProblem', () => {
  // Then
  assert.deepEqual(indexingProblems(true, { '/index.html': '<meta name="robots" content="index, follow">' }, INDEXABLE_HEADERS), []);
  assert.deepEqual(indexingProblems(true, { '/index.html': '<title>x</title>' }, null), []);
});

test('givenTheCommittedHeadersAndTheBrandSource_whenCompared_thenTheyAgree', () => {
  // Then: public/_headers is static, so the gate is what ties it to indexing.marketing
  assert.deepEqual(indexingProblems(indexing.marketing, {}, readFileSync(new URL('../public/_headers', import.meta.url), 'utf8')), []);
});

// ==================== PREVIEW FORM TESTS ====================

test('givenPreviewFormThatCannotSend_whenChecked_thenPasses', () => {
  assert.deepEqual(formProblems({ '/early-access/index.html': '<form class="form" method="dialog"><fieldset disabled></fieldset></form>' }), []);
});

test('givenFormThatCouldSendWhatIsTyped_whenChecked_thenFails', () => {
  assert.equal(formProblems({ '/a.html': '<form class="form"><input name="email"></form>' }).length, 1);
  assert.equal(formProblems({ '/a.html': '<form method="post" action="/waitlist">' }).length, 2);
  assert.equal(formProblems({ '/a.html': '<form method="dialog"><button formmethod="get" formaction="/x">Go</button></form>' }).length, 1);
});

// ==================== DEPLOYMENT TESTS ====================

// Decisions 168 and 173: the placeholder origin is kept for local builds, and any preview or public
// deployment fails while it, a placeholder security contact or an unapproved contact remains
// (`npm run check:deployment`).
const realOrigin = 'https://www.final-domain.dev';
const realContact = `${realOrigin}/security/#reporting`;

test('givenPlaceholderOriginOrContact_whenCheckedForDeployment_thenFails', () => {
  assert.equal(deploymentProblems('https://marketing-site.invalid', 'https://marketing-site.invalid/security/#reporting', true).length, 2);
  assert.equal(deploymentProblems('https://site.test', 'mailto:security@example.com', true).length, 2);
  assert.equal(deploymentProblems('http://marketing.example.org', 'https://marketing.example.org/security/', true).length, 2);
});

test('givenReservedNamesInAnyForm_whenCheckedForDeployment_thenEachOriginFails', () => {
  for (const origin of ['https://example.com.', 'https://WWW.EXAMPLE.COM', 'https://127.0.0.1', 'https://[::1]', 'https://foo.local',
    'https://site.home.arpa', 'https://app.internal', 'https://user@www.final-domain.dev', 'https://intranet']) {
    assert.equal(deploymentProblems(origin, realContact, true).length, 1, origin);
  }
});

test('givenMailtoContactWithAnyReservedAddress_whenCheckedForDeployment_thenFails', () => {
  for (const contact of ['mailto:security%40example.com', 'mailto:security@final-domain.dev,ops@example.org', 'mailto:SECURITY@EXAMPLE.COM?subject=report', 'tel:+15550100',
    'mailto:security', 'mailto:%E0%A4%A']) {
    assert.equal(deploymentProblems(realOrigin, contact, true).length, 1, contact);
  }
});

test('givenRealHttpsOriginAndApprovedContact_whenCheckedForDeployment_thenPasses', () => {
  assert.deepEqual(deploymentProblems(realOrigin, realContact, true), []);
  assert.deepEqual(deploymentProblems(realOrigin, 'mailto:security@final-domain.dev?subject=report', true), []);
});

test('givenRealContactNotYetApproved_whenCheckedForDeployment_thenFails', () => {
  assert.deepEqual(deploymentProblems(realOrigin, realContact, false), ['the security.txt contact is not approved yet (MW-Q29): set securityTxt.contactApproved after the decision']);
});

test('givenCommittedSiteConfig_whenCheckedForDeployment_thenOnlyThePlaceholderOriginFails', () => {
  // The contact is a page of the site, so it is a placeholder for as long as the origin is.
  const problems = deploymentProblems(siteOrigin, siteSecurityTxt.contact, siteSecurityTxt.contactApproved);
  assert.equal(problems.length, 2);
  assert.equal(problems.every((problem) => problem.includes('is a placeholder')), true);
  const contact = `${realOrigin}${siteSecurityTxt.contact.slice(siteOrigin.length)}`;
  assert.deepEqual(deploymentProblems(realOrigin, contact, siteSecurityTxt.contactApproved), []);
});

// ==================== MW.5: THE PREVIEW ORIGIN AT BUILD TIME (decision 173) ====================

test('givenPreviewOriginAtBuild_whenResolved_thenUsedForMetadataAndAnythingElseRefused', async () => {
  const { metadataOriginFor, PREVIEW_ORIGIN } = await import('../src/config/deployment.ts');
  assert.equal(metadataOriginFor(undefined), siteOrigin);
  assert.equal(metadataOriginFor(''), siteOrigin);
  assert.equal(metadataOriginFor('https://marketing-preview.acct-label.workers.dev'), 'https://marketing-preview.acct-label.workers.dev');
  for (const value of ['https://marketing.acct.workers.dev', 'http://marketing-preview.acct.workers.dev', 'https://marketing-preview.acct.workers.dev/', 'https://marketing-preview.acct.workers.dev.evil.test',
    'https://marketing-preview.a.b.workers.dev', 'https://evil.test', 'https://marketing-preview.-x.workers.dev']) {
    assert.throws(() => metadataOriginFor(value), /MARKETING_SITE_ORIGIN/, value);
    assert.equal(PREVIEW_ORIGIN.test(value), false, value);
  }
  // A preview origin passes the deployment gate's origin rule; the contact approval still gates it.
  assert.deepEqual(deploymentProblems('https://marketing-preview.acct-label.workers.dev', 'https://marketing-preview.acct-label.workers.dev/security/#reporting', true), []);
});
