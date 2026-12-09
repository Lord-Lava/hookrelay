import type { ReactNode } from 'react';

import { AppShell } from '#components/AppShell/AppShell.tsx';
import { PageProblemView } from '#components/ProblemView/ProblemView.tsx';
import { loadOrganization, organizationParam, orNotFound } from '#server/dal/pages.ts';
import { getCurrentUser } from '#server/dal/session.ts';
import { shellProps } from '#server/shell.ts';

/**
 * The shell of an organization's pages (docs/design/dashboard.md D.1 and E.1): the organization of
 * the path, read once per render, gives the switcher's current entry and the sections the role may
 * open. Another organization's ID, an unknown one and a deactivated one are "not found" alike.
 */
export default async function OrganizationLayout({
  children,
  params,
}: Readonly<{ children: ReactNode; params: Promise<{ organizationId: string }> }>) {
  const organizationId = await organizationParam(params);
  const [user, loaded] = await Promise.all([getCurrentUser(), loadOrganization(organizationId)]);
  orNotFound(loaded);
  if (loaded.kind === 'problem') {
    return (
      <AppShell {...shellProps(user, null)}>
        <PageProblemView problem={loaded.problem} requestId={loaded.requestId} retryHref={`/organizations/${organizationId}`} />
      </AppShell>
    );
  }
  return <AppShell {...shellProps(user, loaded.value)}>{children}</AppShell>;
}
