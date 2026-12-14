// Starlight route middleware (https://starlight.astro.build/guides/route-data/): the archived copy
// of a release (DOCS_ARCHIVE=1, src/release.ts; Section 5.8) is served under /vX.Y/ and is not the
// documentation readers should land on, so every page's canonical link and og:url name the same
// path on the latest documentation at the site's root. Builds other than an archive are unchanged.
import { defineRouteMiddleware } from '@astrojs/starlight/route-data';
import { origins } from './brand.ts';
import { releaseInfo } from './release.ts';

/** The latest documentation's URL of an archived page's path: /v0.3/api/ -> https://docs…/api/. */
export function latestUrl(pathname: string, prefix: string): string {
  const rest = pathname.startsWith(`${prefix}/`) ? pathname.slice(prefix.length) : pathname;
  return new URL(rest, origins.docs).href;
}

export const onRequest = defineRouteMiddleware((context) => {
  const release = releaseInfo();
  if (!release.archive) return;
  const latest = latestUrl(context.url.pathname, release.prefix);
  for (const entry of context.locals.starlightRoute.head) {
    if (entry.tag === 'link' && entry.attrs?.rel === 'canonical') entry.attrs.href = latest;
    if (entry.tag === 'meta' && entry.attrs?.property === 'og:url') entry.attrs.content = latest;
  }
});
