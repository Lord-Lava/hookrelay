import type { Metadata } from 'next';

import { DeactivateOrganizationForm } from '#components/DeactivateOrganizationForm/DeactivateOrganizationForm.tsx';
import { OrganizationNameForm } from '#components/OrganizationNameForm/OrganizationNameForm.tsx';
import { PageHeader } from '#components/PageHeader/PageHeader.tsx';
import { ForbiddenView } from '#components/ProblemView/ProblemView.tsx';
import { loadOrganization, organizationParam } from '#server/dal/pages.ts';
import { can } from '#server/permissions.ts';

import { deactivateOrganizationAction, renameOrganizationAction } from './actions.ts';

type Props = { readonly params: Promise<{ organizationId: string }> };

export async function generateMetadata({ params }: Props): Promise<Metadata> {
  const loaded = await loadOrganization(await organizationParam(params));
  return { title: loaded.kind === 'ok' ? `Settings · ${loaded.value.name}` : 'Settings' };
}

/**
 * Organization settings (docs/FRONTEND_PLAN.md section 6, design E.5): the name (ORG_UPDATE, owners
 * and admins) and, for owners only (ORG_DEACTIVATE), the danger zone with deactivation (step F.7).
 * Admins see no deactivation control; their crafted call gets the backend's 403. Developers and
 * viewers have no sidebar item; a typed URL shows the permission page.
 */
export default async function OrganizationSettingsPage({ params }: Props) {
  const organizationId = await organizationParam(params);
  const loaded = await loadOrganization(organizationId);
  if (loaded.kind !== 'ok') {
    return null;
  }
  const organization = loaded.value;
  const base = `/organizations/${organization.id}`;
  if (!can(organization.role, 'ORG_UPDATE')) {
    return <ForbiddenView organizationName={organization.name} back={{ href: base, label: 'the overview' }} />;
  }
  return (
    <>
      <PageHeader title="Organization settings" crumbs={[{ label: organization.name, href: base }, { label: 'Settings' }]} />
      <section aria-labelledby="settings-name">
        <h2 id="settings-name">Name</h2>
        <OrganizationNameForm action={renameOrganizationAction} submitLabel="Save name" pendingLabel="Saving…" defaultName={organization.name} />
      </section>
      {can(organization.role, 'ORG_DEACTIVATE') ? (
        <DeactivateOrganizationForm organizationName={organization.name} action={deactivateOrganizationAction} />
      ) : null}
    </>
  );
}
