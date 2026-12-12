// robots.txt (Section 10): an unreleased preview disallows everything. It is not a protection; the
// allowlist and the publication scanner keep internal material off the site.
import type { APIRoute } from 'astro';
import { releaseInfo } from '../release.ts';

export const GET: APIRoute = ({ site }) => {
  const body = releaseInfo().preview
    ? 'User-agent: *\nDisallow: /\n'
    : `User-agent: *\nAllow: /\n\nSitemap: ${new URL('sitemap-index.xml', site).href}\n`;
  return new Response(body, { headers: { 'Content-Type': 'text/plain; charset=utf-8' } });
};
