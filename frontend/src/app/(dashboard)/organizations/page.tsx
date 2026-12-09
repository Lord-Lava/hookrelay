import { Plus } from 'lucide-react';
import type { Metadata } from 'next';
import Link from '#components/Link/Link.tsx';
import { redirect } from 'next/navigation';

import { AppShell } from '#components/AppShell/AppShell.tsx';
import { Banner } from '#components/Banner/Banner.tsx';
import { button } from '#components/Button/Button.tsx';
import { DataTable } from '#components/DataTable/DataTable.tsx';
import { PageHeader } from '#components/PageHeader/PageHeader.tsx';
import { PageProblemView } from '#components/ProblemView/ProblemView.tsx';
import { RelativeTime } from '#components/RelativeTime/RelativeTime.tsx';
import { ROLE_LABELS } from '#lib/roles.ts';
import { listOrganizations } from '#server/dal/organizations.ts';
import { load } from '#server/dal/pages.ts';
import { getCurrentUser } from '#server/dal/session.ts';
import { shellProps } from '#server/shell.ts';

import styles from './organizations.module.css';

export const metadata: Metadata = { title: 'Your organizations' };

/**
 * `/organizations` (docs/FRONTEND_PLAN.md section 6, design wireframe E.4): the bounded list of the
 * user's organizations (at most 100, no pager). Without a membership the user goes to
 * `/onboarding` (F.4 H.1).
 */
export default async function OrganizationsPage({ searchParams }: { readonly searchParams: Promise<Record<string, string | string[] | undefined>> }) {
  const user = await getCurrentUser();
  const left = (await searchParams)['left'] === '1';
  const loaded = await load(listOrganizations);
  const shell = shellProps(user, null);
  if (loaded.kind === 'problem') {
    return (
      <AppShell {...shell}>
        <PageProblemView problem={loaded.problem} requestId={loaded.requestId} retryHref="/organizations" />
      </AppShell>
    );
  }
  if (loaded.value.length === 0 && !left) {
    redirect('/onboarding');
  }
  return (
    <AppShell {...shell}>
      <PageHeader
        title="Your organizations"
        action={
          <Link href="/onboarding" className={button.primary}>
            <Plus className={button.icon} />
            Create organization
          </Link>
        }
      />
      {left ? (
        <Banner tone="success">
          <p>You left the organization.</p>
        </Banner>
      ) : null}
      {loaded.value.length === 0 ? (
        <p>
          You are not a member of any organization. <Link href="/onboarding">Create an organization</Link>, or open an
          invitation link you received.
        </p>
      ) : (
        <DataTable id="organizations-caption" caption="Your organizations" captionHidden columns={['Organization', 'Your role', 'Created']} className={styles['table']}>
          {loaded.value.map((organization) => (
            <tr key={organization.id}>
              <th scope="row">
                <Link href={`/organizations/${organization.id}`}>{organization.name}</Link>
              </th>
              <td>{ROLE_LABELS[organization.role]}</td>
              <td>
                <RelativeTime dateTime={organization.createdAt} />
              </td>
            </tr>
          ))}
        </DataTable>
      )}
    </AppShell>
  );
}
