import type { Metadata } from 'next';

import { CopyButton } from '#components/CopyButton/CopyButton.tsx';
import Link from '#components/Link/Link.tsx';
import { PageHeader } from '#components/PageHeader/PageHeader.tsx';
import { StatusBadge } from '#components/StatusBadge/StatusBadge.tsx';
import { environmentLabel } from '#lib/labels.ts';
import { loadProjectContext, projectParam } from '#server/dal/project-pages.ts';

import { EndpointsPanel, RecentDeadLetters } from './overview-panels.tsx';
import styles from './project.module.css';

type Props = { readonly params: Promise<{ projectId: string }> };

export async function generateMetadata({ params }: Props): Promise<Metadata> {
  const loaded = await loadProjectContext(await projectParam(params));
  return { title: loaded.kind === 'ok' ? `${loaded.value.project.name} · ${loaded.value.organization.name}` : 'Project' };
}

/**
 * The project overview (docs/FRONTEND_PLAN.md section 6, design E.10; PROJECT_READ, every member):
 * the name, the environment, the project ID, the endpoints panel and the recent dead letters (step
 * F.6, ./overview-panels.tsx) and the way to its API keys.
 */
export default async function ProjectPage({ params }: Props) {
  const loaded = await loadProjectContext(await projectParam(params));
  if (loaded.kind !== 'ok') {
    return null;
  }
  const { organization, project } = loaded.value;
  const base = `/projects/${project.id}`;
  return (
    <>
      <PageHeader
        title={project.name}
        crumbs={[{ label: organization.name, href: `/organizations/${organization.id}` }, { label: project.name }]}
        meta={
          <div className={styles['meta']}>
            <StatusBadge status={environmentLabel(project.environment)} />
            <span>
              Project ID <span className={styles['id']}>{project.id.slice(0, 8)}…</span>
            </span>
            <CopyButton value={project.id} label="Copy project ID" />
          </div>
        }
      />
      <EndpointsPanel organization={organization} project={project} />
      <RecentDeadLetters organization={organization} project={project} />
      <section aria-labelledby="project-api-keys" className={styles['section']}>
        <h2 id="project-api-keys">API keys</h2>
        <dl className={styles['links']}>
          <dt>
            <Link href={`${base}/api-keys`}>Manage API keys</Link>
          </dt>
          <dd>Keys authenticate the machine API.</dd>
        </dl>
      </section>
    </>
  );
}
