import type { Metadata } from 'next';

import { CopyButton } from '#components/CopyButton/CopyButton.tsx';
import { PageHeader } from '#components/PageHeader/PageHeader.tsx';
import { ProjectForm } from '#components/ProjectForm/ProjectForm.tsx';
import { ForbiddenView } from '#components/ProblemView/ProblemView.tsx';
import { ENVIRONMENT_LABELS } from '#lib/environments.ts';
import { loadProjectContext, projectParam } from '#server/dal/project-pages.ts';
import { can } from '#server/permissions.ts';

import styles from '../project.module.css';
import { renameProjectAction } from './actions.ts';

type Props = { readonly params: Promise<{ projectId: string }> };

export async function generateMetadata({ params }: Props): Promise<Metadata> {
  const loaded = await loadProjectContext(await projectParam(params));
  return { title: loaded.kind === 'ok' ? `Settings · ${loaded.value.project.name} · ${loaded.value.organization.name}` : 'Project settings' };
}

/**
 * Project settings (docs/FRONTEND_PLAN.md section 6, design E.11; PROJECT_MANAGE, owners and
 * admins): the name, the environment (which never changes) and the project ID. There is no project
 * deletion in the API. Developers and viewers have no sidebar item; a typed URL shows the
 * permission page.
 */
export default async function ProjectSettingsPage({ params }: Props) {
  const loaded = await loadProjectContext(await projectParam(params));
  if (loaded.kind !== 'ok') {
    return null;
  }
  const { organization, project } = loaded.value;
  const base = `/projects/${project.id}`;
  if (!can(organization.role, 'PROJECT_MANAGE')) {
    return <ForbiddenView organizationName={organization.name} back={{ href: base, label: 'the project' }} />;
  }
  return (
    <>
      <PageHeader
        title="Project settings"
        crumbs={[{ label: organization.name, href: `/organizations/${organization.id}` }, { label: project.name, href: base }, { label: 'Settings' }]}
      />
      <section aria-labelledby="settings-name" className={styles['section']}>
        <h2 id="settings-name">Name</h2>
        <ProjectForm mode="rename" action={renameProjectAction} defaultName={project.name} />
      </section>
      <section aria-labelledby="settings-environment" className={styles['section']}>
        <h2 id="settings-environment">Environment</h2>
        <p>
          {ENVIRONMENT_LABELS[project.environment]}. The environment of a project cannot be changed; create another project for another
          environment.
        </p>
      </section>
      <section aria-labelledby="settings-id" className={styles['section']}>
        <h2 id="settings-id">Project ID</h2>
        <p className={styles['meta']}>
          <span className={styles['id']}>{project.id}</span>
          <CopyButton value={project.id} label="Copy project ID" />
        </p>
      </section>
    </>
  );
}
