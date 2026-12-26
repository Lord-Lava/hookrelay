// The origin the built pages name in their absolute metadata (og:url, og:image, JSON-LD,
// security.txt), at build time only (never imported by the Worker). It is the site's origin of
// src/config/site.ts, except in the build of a preview deployment (MW.5, decision 173: "MW.5 sets the
// preview origin"), where the deploy workflow passes the preview's workers.dev origin in
// MARKETING_SITE_ORIGIN. That origin names the maintainer's account subdomain, so it lives in a GitHub
// repository variable, never in the repository. The Worker's production origin stays site.ts's.
import { securityTxt, siteOrigin } from './site.ts';

/** A preview origin: the preview Worker on the account's workers.dev subdomain, nothing else. */
export const PREVIEW_ORIGIN = /^https:\/\/marketing-preview\.[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?\.workers\.dev$/;

/** The metadata origin for `value` (MARKETING_SITE_ORIGIN): unset or empty keeps site.ts's; anything but a preview origin throws. */
export function metadataOriginFor(value: string | undefined): string {
  if (value === undefined || value === '') return siteOrigin;
  if (!PREVIEW_ORIGIN.test(value)) throw new Error('MARKETING_SITE_ORIGIN must be https://marketing-preview.<account subdomain>.workers.dev');
  return value;
}

export const metadataOrigin = metadataOriginFor(process.env.MARKETING_SITE_ORIGIN);

/** A preview deployment's build: every page carries the working-name banner (MW-D23). */
export const previewBuild = metadataOrigin !== siteOrigin;

/** The security.txt contact: a page of the site moves to the metadata origin with the rest; any other contact stays as decided. */
export const securityContact = securityTxt.contact.startsWith(`${siteOrigin}/`)
  ? `${metadataOrigin}${securityTxt.contact.slice(siteOrigin.length)}`
  : securityTxt.contact;
