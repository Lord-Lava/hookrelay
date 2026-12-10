import type { Metadata } from 'next';

import { PageHeader } from '#components/PageHeader/PageHeader.tsx';
import { ProjectForm } from '#components/ProjectForm/ProjectForm.tsx';
import { ForbiddenView } from '#components/ProblemView/ProblemView.tsx';
import { loadOrganization, organizationParam } from '#server/dal/pages.ts';
import { can } from '#server/permissions.ts';

import { createProjectAction } from './actions.ts';

type Props = { readonly params: Promise<{ organizationId: string }> };

export async function generateMetadata({ params }: Props): Promise<Metadata> {
  const loaded = await loadOrganization(await organizationParam(params));
  return { title: loaded.kind === 'ok' ? `New project · ${loaded.value.name}` : 'New project' };
}

/**
 * Project creation (docs/FRONTEND_PLAN.md section 6, design E.9; PROJECT_MANAGE, owners and
 * admins): a name and an environment chosen deliberately (none is preselected). Developers and
 * viewers never see the "New project" action; a typed URL shows the permission page.
 */
export default async function NewProjectPage({ params }: Props) {
  const organizationId = await organizationParam(params);
  const loaded = await loadOrganization(organizationId);
  if (loaded.kind !== 'ok') {
    return null;
  }
  const organization = loaded.value;
  const base = `/organizations/${organization.id}`;
  if (!can(organization.role, 'PROJECT_MANAGE')) {
    return <ForbiddenView organizationName={organization.name} back={{ href: base, label: 'the overview' }} />;
  }
  return (
    <>
      <PageHeader
        title="Create a project"
        crumbs={[{ label: organization.name, href: base }, { label: 'Projects', href: `${base}#projects` }, { label: 'New project' }]}
      />
      <ProjectForm mode="create" action={createProjectAction} cancelHref={base} />
    </>
  );
}
