// The sidebar of the site (Section 5.1). Labels are brand-free; the routes are the allowlisted
// routes of public-sources.json.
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
];
