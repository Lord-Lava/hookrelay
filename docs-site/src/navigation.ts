// The sidebar of the site (Section 5.1). Labels are brand-free; the routes are the allowlisted
// routes of public-sources.json. The API reference's resource groups and operation pages come from
// the public projection (src/reference/model.ts), in the contract's tag order. A page outside the
// build's release range (its `since` and `until`, src/release-filter.ts) is not built, so its entry
// is left out, and so is a group left without entries.
import { existsSync } from 'node:fs';
import path from 'node:path';
import { SITE_ROOT } from '../scripts/lib/paths.ts';
import { inRelease, pageRange } from './release-filter.ts';
import { releaseInfo } from './release.ts';
import { reference } from './reference/model.ts';

const api = reference();
const { tag } = releaseInfo();

/** The content file of a slug (Starlight's own mapping: a file or a directory's index). */
export function contentFile(slug: string, root: string = path.join(SITE_ROOT, 'src', 'content', 'docs')): string {
  const candidates = [`${slug}.mdx`, `${slug}.md`, `${slug}/index.mdx`, `${slug}/index.md`].map((name) => path.join(root, name));
  const file = candidates.find((candidate) => existsSync(candidate));
  if (file === undefined) throw new Error(`sidebar: no content file for the slug ${slug}`);
  return file;
}

type Item = { label: string; slug?: string; link?: string; items?: Item[] };

/** The sidebar without the entries whose page is outside the release range of `release`. */
export function forRelease(items: Item[], release: string | null, file: (slug: string) => string = contentFile): Item[] {
  return items.flatMap((item): Item[] => {
    if (item.slug !== undefined) return inRelease(pageRange(file(item.slug), '/'), release) ? [item] : [];
    if (item.items === undefined) return [item];
    const kept = forRelease(item.items, release, file);
    return kept.length === 0 ? [] : [{ ...item, items: kept }];
  });
}

const entries: Item[] = [
  { label: 'Home', link: '/' },
  { label: 'Quickstart', slug: 'quickstart' },
  {
    label: 'Concepts',
    items: [
      { label: 'Projects and API keys', slug: 'concepts/projects-and-api-keys' },
      { label: 'Events and idempotency', slug: 'concepts/events-and-idempotency' },
      { label: 'Endpoints and subscriptions', slug: 'concepts/endpoints-and-subscriptions' },
      { label: 'Endpoint URL rules', slug: 'concepts/endpoint-url-rules' },
      { label: 'Webhook signatures', slug: 'concepts/webhook-signatures' },
      { label: 'Delivery lifecycle', slug: 'concepts/delivery-lifecycle' },
      { label: 'Retries and duplicates', slug: 'concepts/retries-and-duplicates' },
      { label: 'Replay and dead letters', slug: 'concepts/replay-and-dead-letters' },
    ],
  },
  {
    label: 'Guides',
    items: [
      { label: 'Verify signatures', slug: 'guides/verify-signatures' },
      { label: 'Build an idempotent receiver', slug: 'guides/idempotent-receiver' },
      { label: 'Rotate a signing secret', slug: 'guides/rotate-signing-secret' },
      { label: 'Test locally', slug: 'guides/test-locally' },
      { label: 'Troubleshoot deliveries', slug: 'guides/troubleshoot-deliveries' },
      { label: 'Dashboard tour', slug: 'guides/dashboard-tour' },
    ],
  },
  {
    label: 'API reference',
    items: [
      { label: 'Overview', slug: 'api' },
      { label: 'Authentication', slug: 'api/authentication' },
      { label: 'Errors', slug: 'api/errors' },
      { label: 'Pagination', slug: 'api/pagination' },
      { label: 'Idempotent requests', slug: 'api/idempotency' },
      { label: 'Request IDs', slug: 'api/request-ids' },
      { label: 'Limits', slug: 'api/limits' },
      { label: 'Versioning', slug: 'api/versioning' },
      ...api.tags.map((tag) => ({
        label: tag.label,
        items: tag.operations.map((operation) => ({ label: operation.label, link: operation.route })),
      })),
      { label: 'Webhooks', items: api.webhooks.map((webhook) => ({ label: webhook.label, link: webhook.route })) },
      { label: 'Schemas', link: '/api/schemas/' },
    ],
  },
  { label: 'Changelog', slug: 'changelog' },
  { label: 'Support and security', slug: 'support' },
];

export const sidebar = forRelease(entries, tag);
