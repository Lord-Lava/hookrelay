import NextLink from 'next/link';
import type { ComponentProps } from 'react';

/**
 * `next/link` without prefetching. Every dashboard route renders per request behind the BFF's
 * session, so a prefetch is a real request: from a public page it would follow the proxy's
 * redirect into `/auth/login` and start a sign-in (a login transaction, a sign-in bucket token and
 * a `__Host-hr_login` cookie), and from a signed-in page it would call the console API for a page
 * the user may never open. Navigation stays client-side on click.
 */
export default function Link(props: Omit<ComponentProps<typeof NextLink>, 'prefetch'>) {
  return <NextLink {...props} prefetch={false} />;
}
