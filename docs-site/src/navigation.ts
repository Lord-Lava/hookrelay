// The sidebar of the site (Section 5.1). Labels are brand-free; the routes are the allowlisted
// routes of public-sources.json. The API reference's resource groups and operation pages come from
// the public projection (src/reference/model.ts), in the contract's tag order.
import { reference } from './reference/model.ts';

const api = reference();

export const sidebar = [
  { label: 'Home', link: '/' },
  { label: 'Quickstart', slug: 'quickstart' },
  {
    label: 'Concepts',
    items: [
      { label: 'Webhook signatures', slug: 'concepts/webhook-signatures' },
      { label: 'Retries and duplicates', slug: 'concepts/retries-and-duplicates' },
    ],
  },
  {
    label: 'Guides',
    items: [{ label: 'Verify signatures', slug: 'guides/verify-signatures' }],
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
];
