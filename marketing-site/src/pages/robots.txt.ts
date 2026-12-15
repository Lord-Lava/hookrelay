// robots.txt: crawling is allowed while every response carries X-Robots-Tag: noindex (plan MW-D22);
// no sitemap is published until indexing is switched on.
export function GET(): Response {
  return new Response('User-agent: *\nAllow: /\n', { headers: { 'Content-Type': 'text/plain; charset=utf-8' } });
}
