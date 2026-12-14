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

/** Site routes. Every internal link on the site comes from here. */
export const routes = {
  home: '/',
  howItWorks: '/how-it-works/',
  playground: '/playground/',
  security: '/security/',
  faq: '/faq/',
  beta: '/beta/',
  designPartners: '/design-partners/',
  privacy: '/privacy/',
  terms: '/terms/',
} as const;

/** The primary navigation, in order. */
export const navigation = [
  { label: 'How it works', href: routes.howItWorks },
  { label: 'Playground', href: routes.playground },
  { label: 'Security', href: routes.security },
  { label: 'FAQ', href: routes.faq },
] as const;

/** Calls to action (maintainer direction 2026-12-15, section 2: wording verbatim). */
export const calls = {
  primary: { label: 'Join the private beta', href: routes.beta },
  secondary: { label: 'Explore the playground', href: routes.playground },
} as const;

/**
 * External links. Developer documentation is linked only once it is published (plan 6.2, DD.6);
 * the security-report route follows MW-Q29. Until then the site links to nothing outside itself.
 */
export const external = {
  docs: null,
  securityReport: null,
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
