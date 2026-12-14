// The only place in docs-site/ that names the product (decision D-DD29 of
// docs/DEVELOPER_DOCS_PLAN.md, 2026-12-11). A rebrand changes this file and nothing else in
// docs-site/: astro.config.mjs, the components, the MDX pages, the head and meta tags, the checks
// and the end-to-end tests read every brand-bearing value from here. scripts/check-brand.ts fails
// the lint step when the product name or its domain appears anywhere else in docs-site/ (outside
// the lock files and the short allowlist in that script).
//
// Wire contracts are not brand text: the API key prefix, the problem-type URN namespace, the
// authentication challenge realms and the webhook header and secret names are part of the HTTP contract (docs/openapi.yaml,
// docs/receiving-webhooks.md) and keep their exact spelling after a rebrand. They live in
// `wireContract` below, so pages show them verbatim and applyBrand() never rewrites them.
//
// Plain data and erasable TypeScript only: Node runs this file directly (type stripping) for the
// checks, Vite loads it for astro.config.mjs, and the MDX pages and components import it.

const domain = 'hook-relay.dev';

export const brand = {
  /** The product name as it appears in prose. */
  productName: 'HookRelay',
  /** The short form for tight UI (the header wordmark). Equal to the name today; a rebrand may shorten it. */
  shortName: 'HookRelay',
  /** The registrable domain of every public host. */
  domain,
  hosts: {
    docs: `docs.${domain}`,
    api: `api.${domain}`,
    dashboard: `app.${domain}`,
    auth: `auth.${domain}`,
  },
  /** The Cloudflare Pages project (D-DD23); its pages.dev hosts get noindex (DD.5). */
  pagesProject: 'hookrelay-docs',
  github: {
    owner: 'Lord-Lava',
    repository: 'hookrelay',
  },
  /** The site title (header, <title> suffix, og:site_name). */
  siteTitle: 'HookRelay Docs',
  /** The default meta description. */
  siteDescription:
    'Developer documentation for HookRelay: send events with the machine API and receive signed webhooks with at-least-once delivery.',
  /**
   * How the contract sources (docs/openapi.yaml, docs/receiving-webhooks.md) spell the product and
   * its domain. They are not brand-parameterised, so after a rebrand these stay as written there
   * until those files change, and applyBrand() maps them to the values above.
   */
  contractSources: {
    productName: 'HookRelay',
    domain: 'hook-relay.dev',
  },
} as const;

/** Absolute origins derived from the hosts. */
export const origins = {
  docs: `https://${brand.hosts.docs}`,
  api: `https://${brand.hosts.api}`,
  dashboard: `https://${brand.hosts.dashboard}`,
  auth: `https://${brand.hosts.auth}`,
} as const;

const repositoryUrl = `https://github.com/${brand.github.owner}/${brand.github.repository}`;

/** Public links into the repository: the only two files the site may link to (Section 6.2). */
export const repositoryLinks = {
  repository: repositoryUrl,
  securityPolicy: `${repositoryUrl}/blob/main/SECURITY.md`,
  licence: `${repositoryUrl}/blob/main/LICENSE`,
} as const;

/**
 * Support and security contacts (Q-DD09's recommendation, PROPOSED in DD.4): a dedicated support
 * address on the brand's domain, monitored by the maintainer, and security reports through GitHub
 * private vulnerability reporting, as SECURITY.md states. The publication scanner allows exactly the
 * addresses listed here. Before launch the address must receive mail and be monitored, and private
 * vulnerability reporting must be enabled (Section 12, criterion 10).
 */
export const contacts = {
  securityReport: `${repositoryUrl}/security/advisories/new`,
  support: `support@${domain}`,
} as const;

/** Wire contracts shown verbatim (never brand text; see the header comment). */
export const wireContract = {
  apiKeyPrefix: 'hr_live_',
  /** The one documented API key placeholder (Section 6.5); it has the format of a real key. */
  apiKeyPlaceholder: 'hr_live_XXXXXXXXXXXX_XXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXX',
  problemTypePrefix: 'urn:hookrelay:problem:',
  /** The realm of the machine API's WWW-Authenticate challenge (docs/openapi.yaml). */
  apiKeyRealm: 'realm="hookrelay"',
  /** The realm of the console API's challenge (not published; protected all the same). */
  consoleRealm: 'realm="hookrelay-console"',
  signingSecretPrefix: 'whsec_',
  headers: ['webhook-id', 'webhook-timestamp', 'webhook-signature'],
} as const;

const TOKENS: Record<string, string> = {
  productName: brand.productName,
  shortName: brand.shortName,
  docsHost: brand.hosts.docs,
  apiHost: brand.hosts.api,
  dashboardHost: brand.hosts.dashboard,
  apiOrigin: origins.api,
  dashboardOrigin: origins.dashboard,
};

/**
 * Replaces `{productName}`-style tokens (claims.json, test fixtures) with their brand values. An
 * unknown token throws, so a typo cannot reach a page.
 */
export function applyBrandTokens(text: string): string {
  return text.replace(/\{([A-Za-z]+)\}/g, (match, name: string) => {
    const value = TOKENS[name];
    if (value === undefined) {
      throw new Error(`unknown brand token ${match}`);
    }
    return value;
  });
}

/**
 * The substitution step for text that the site derives from the contract sources, which name the
 * product as `brand.contractSources` spells it. It maps that name and domain to the current brand
 * and leaves every wire contract untouched: the problem-type URN namespace, the API key prefix and
 * the challenge realms are cut out before the replacement and put back unchanged. DD.2's public projection applies it
 * to every description and summary it publishes (scripts/public-openapi.ts already does for the
 * projection's text); a page that quotes docs/receiving-webhooks.md applies it the same way.
 */
export function applyBrand(text: string,
  source: { productName: string; domain: string } = brand.contractSources,
  target: { productName: string; domain: string } = brand): string {
  // Longest first, so a realm that extends another is cut out whole.
  const protectedTokens: readonly string[] = [wireContract.problemTypePrefix, wireContract.apiKeyPrefix,
    wireContract.apiKeyRealm, wireContract.consoleRealm].sort((first, second) => second.length - first.length);
  const parts = text.split(new RegExp(`(${protectedTokens.map(escapeRegExp).join('|')})`));
  return parts
    .map((part) => (protectedTokens.includes(part)
      ? part
      : part.split(source.productName).join(target.productName).split(source.domain).join(target.domain)))
    .join('');
}

function escapeRegExp(text: string): string {
  return text.replace(/[.*+?^${}()|[\]\\]/g, '\\$&');
}
