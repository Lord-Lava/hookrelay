// The site's configuration: routes, navigation, links and metadata. The brand-bearing values (the
// product name, the wordmark text, the product's domain, the repository, the site's origin and the
// indexing flag) come from ./brand.ts, which scripts/build-brand.py generates from the shared brand
// registry (brand/brand.json), and are re-exported here. A rebrand changes the registry (and, for the
// mark, the one SVG asset src/assets/brand/mark.svg) and nothing in this file.
import { brand, indexing, siteOrigin } from './brand.ts';

export { brand, indexing, siteOrigin };

/**
 * Hosts under the brand domain that the built site may name (scripts/check-publication.ts fails on
 * any other). None yet: the documentation link stays null until DD.6 launches docs.<domain>.
 */
export const publicHosts: readonly string[] = [];

/** Site routes. Every internal link on the site comes from here. */
export const routes = {
  home: '/',
  howItWorks: '/how-it-works/',
  playground: '/playground/',
  security: '/security/',
  faq: '/faq/',
  earlyAccess: '/early-access/',
  designPartners: '/design-partners/',
  privacy: '/privacy/',
  terms: '/terms/',
  // The waitlist's utility pages (MW.4): reached from the form and from links in its mail only.
  checkEmail: '/waitlist/check-email/',
  confirm: '/confirm/',
  manage: '/manage/',
} as const;

/** The primary navigation, in order. */
export const navigation = [
  { label: 'How it works', href: routes.howItWorks },
  { label: 'Playground', href: routes.playground },
  { label: 'Security', href: routes.security },
  { label: 'FAQ', href: routes.faq },
] as const;

/** Where the calls to action lead (their labels are copy: src/content/chrome.ts). */
export const calls = {
  primary: `${routes.earlyAccess}#waitlist`,
  secondary: routes.playground,
} as const;

/**
 * External links: the only addresses outside the site that a page may link to (scripts/check-links.ts
 * fails on any other). Security reports go through the private vulnerability reporting form of the
 * repository (MW-Q29, decision 490), which the security page links to. Developer documentation is
 * linked only once it is published (plan 6.2, DD.6).
 */
export const external = {
  docs: null,
  securityReport: `https://github.com/${brand.github.owner}/${brand.github.repository}/security/advisories/new`,
} as const;

/**
 * /.well-known/security.txt (RFC 9116). The contact is the security page's reporting
 * section, which says how to report and links to the form (external.securityReport). The build fails
 * once `expires` has passed or when it lies more than a year after `reviewed`, and warns within 30
 * days of expiry (scripts/check-metadata.ts), so the file is reviewed at least once a year without a
 * required check starting to fail on a calendar date while the file is still valid.
 */
export const securityTxt = {
  contact: `${siteOrigin}${routes.security}#reporting`,
  /** The maintainer approved the reporting route (MW-Q29, decision 490); deployments need it. */
  contactApproved: true,
  /** The date the file was last reviewed; Expires may lie at most a year after it. */
  reviewed: '2026-12-27',
  expires: '2027-06-27T00:00:00.000Z',
  preferredLanguages: 'en',
} as const;

/** The shared Open Graph image (rendered by scripts/og.ts in the pinned Playwright image). */
export const openGraph = {
  image: '/og/default.png',
  width: 1200,
  height: 630,
} as const;

const TOKENS: Record<string, string> = {
  productName: brand.productName,
};

/** Replaces `{productName}` tokens (claims.json uses them). An unknown token throws. */
export function applyBrandTokens(text: string): string {
  return text.replace(/\{([A-Za-z]+)\}/g, (match, name: string) => {
    const value = TOKENS[name];
    if (value === undefined) throw new Error(`unknown brand token ${match}`);
    return value;
  });
}
