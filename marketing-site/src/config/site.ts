// The only module of marketing-site/ that holds brand-bearing values: the product name, the
// wordmark text, domains and external links. A rebrand changes this file (and, for the mark, the
// one SVG asset src/assets/brand/mark.svg) and nothing else. MW.1 replaces these values with the
// shared brand registry (brand/brand.json); the shape stays.
//
// PROVISIONAL: the product name, the wordmark and the "Cadence" mark are not final (maintainer
// direction 2026-12-15, section 6). Nothing on the site may depend on the spelling.

export const brand = {
  /** The product name as it appears in prose. Provisional. */
  productName: 'HookRelay',
  /** The live-text wordmark next to the mark (never outlined into a drawing while provisional). */
  wordmark: 'HookRelay',
  /** True until the maintainer approves the final name (MW-Q03). */
  provisional: true,
  /** The registrable domain. Provisional, as the name is. */
  domain: 'hook-relay.dev',
} as const;

/**
 * Whether search engines may index the site (plan MW-D22): false until the public launch. The shared
 * registry's `indexing.marketing` (brand/brand.json) holds the same flag; once MW.1 and this site are
 * both on main, the generated brand module supplies it (brand/README.md, "The marketing site"). Today
 * it decides whether the build publishes llms.txt (scripts/llms-txt.ts) and whether
 * src/layouts/Base.astro writes the noindex robots meta. public/_headers is static: the launch change
 * removes its X-Robots-Tag in the same commit, and scripts/check-metadata.ts and the llms gate fail
 * any build whose pages or headers disagree with this flag.
 */
export const indexing = {
  marketing: false,
} as const;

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
 * External links. Developer documentation is linked only once it is published (plan 6.2, DD.6);
 * the security-report route follows MW-Q29. Until then the site links to nothing outside itself.
 */
export const external = {
  docs: null,
  securityReport: null,
} as const;

/**
 * The site's origin, for the absolute URLs that metadata needs (Open Graph, JSON-LD, security.txt).
 * The marketing site is never served on the product's domain or a subdomain of it (plan SEC-15), and
 * its own domain is decided with the name (MW.6), so until then the origin is a reserved name that
 * can never resolve (RFC 6761 .invalid); MW.5 and MW.6 replace it before any deployment, and
 * scripts/check-metadata.ts refuses an origin under the product's domain.
 */
export const siteOrigin = 'https://marketing-site.invalid';

/**
 * /.well-known/security.txt (RFC 9116). The contact is a placeholder route (the security page's
 * reporting section) until the maintainer decides the reporting route (MW-Q29). The build fails
 * once `expires` has passed or when it lies more than a year after `reviewed`, and warns within 30
 * days of expiry (scripts/check-metadata.ts), so the file is reviewed at least once a year without a
 * required check starting to fail on a calendar date while the file is still valid.
 */
export const securityTxt = {
  contact: `${siteOrigin}${routes.security}#reporting`,
  /** Set only once the maintainer has approved the reporting route (MW-Q29); deployments need it. */
  contactApproved: false,
  /** The date the file was last reviewed; Expires may lie at most a year after it. */
  reviewed: '2026-12-15',
  expires: '2027-06-15T00:00:00.000Z',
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
