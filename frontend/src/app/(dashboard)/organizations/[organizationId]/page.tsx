import { Folder, Plus } from 'lucide-react';
import type { Metadata } from 'next';
import Link from '#components/Link/Link.tsx';

import { Banner } from '#components/Banner/Banner.tsx';
import { button } from '#components/Button/Button.tsx';
import { EmptyState } from '#components/EmptyState/EmptyState.tsx';
import { PageHeader } from '#components/PageHeader/PageHeader.tsx';
import { PageProblemView } from '#components/ProblemView/ProblemView.tsx';
import { ProjectTable } from '#components/ProjectTable/ProjectTable.tsx';
import { ROLE_LABELS } from '#lib/roles.ts';
import { load, loadOrganization, organizationParam } from '#server/dal/pages.ts';
import { listProjects } from '#server/dal/projects.ts';
import { can } from '#server/permissions.ts';

import styles from './organization.module.css';

type Props = {
  readonly params: Promise<{ organizationId: string }>;
  readonly searchParams: Promise<Record<string, string | string[] | undefined>>;
};

export async function generateMetadata({ params }: Props): Promise<Metadata> {
  const loaded = await loadOrganization(await organizationParam(params));
  return { title: loaded.kind === 'ok' ? loaded.value.name : 'Organization' };
}

/**
 * The organization overview (docs/FRONTEND_PLAN.md section 6, design E.1): its name, the user's role,
 * the projects panel with each project's environment (step F.5; "New project" for owners and
 * admins) and links to the sections the role may open. The usage summary arrives with F.8; there
 * is no member count (the members API has no totals).
 */
export default async function OrganizationPage({ params, searchParams }: Props) {
  const organizationId = await organizationParam(params);
  const loaded = await loadOrganization(organizationId);
  if (loaded.kind !== 'ok') {
    return null;
  }
  const organization = loaded.value;
  const joined = (await searchParams)['joined'] === '1';
  const base = `/organizations/${organization.id}`;
  const canCreateProject = can(organization.role, 'PROJECT_MANAGE');
  const projects = await load((call) => listProjects(call, organization.id));
  const newProject = (label: string) => (
    <Link href={`${base}/projects/new`} className={button.primary}>
      <Plus className={button.icon} />
      {label}
    </Link>
  );
  return (
    <>
      <PageHeader
        title={organization.name}
        crumbs={[{ label: 'Organizations', href: '/organizations' }, { label: organization.name }]}
        meta={<p>Your role: {ROLE_LABELS[organization.role]}</p>}
        {...(canCreateProject ? { action: newProject('New project') } : {})}
      />
      {joined ? (
        <Banner tone="success" role="status">
          <p>
            You joined {organization.name} as {ROLE_LABELS[organization.role]}.
          </p>
        </Banner>
      ) : null}
      <section id="projects" aria-labelledby="organization-projects" className={styles['sections']}>
        <h2 id="organization-projects">Projects</h2>
        {projects.kind === 'problem' ? (
          <PageProblemView problem={projects.problem} requestId={projects.requestId} retryHref={base} organizationName={organization.name} headingLevel={2} />
        ) : projects.value.length === 0 ? (
          <EmptyState
            icon={Folder}
            title="No projects yet"
            text={
              canCreateProject
                ? 'A project holds endpoints, API keys and deliveries for one environment.'
                : `A project holds endpoints, API keys and deliveries for one environment. An owner or admin of ${organization.name} can create one.`
            }
            {...(canCreateProject ? { action: newProject('Create a project') } : {})}
          />
        ) : (
          <ProjectTable
            rows={projects.value.map((project) => ({
              id: project.id,
              name: project.name,
              environment: project.environment,
              createdAt: project.createdAt,
            }))}
          />
        )}
      </section>
      <section aria-labelledby="organization-sections" className={styles['sections']}>
        <h2 id="organization-sections">Organization</h2>
        <dl className={styles['links']}>
          <div>
            <dt>
              <Link href={`${base}/members`}>Members</Link>
            </dt>
            <dd>People and their roles</dd>
          </div>
          {can(organization.role, 'INVITATION_MANAGE') ? (
            <div>
              <dt>
                <Link href={`${base}/invitations`}>Invitations</Link>
              </dt>
              <dd>Invite people by link</dd>
            </div>
          ) : null}
          {can(organization.role, 'AUDIT_READ') ? (
            <div>
              <dt>
                <Link href={`${base}/audit`}>Audit log</Link>
              </dt>
              <dd>Every change, newest first</dd>
            </div>
          ) : null}
          {can(organization.role, 'ORG_UPDATE') ? (
            <div>
              <dt>
                <Link href={`${base}/settings`}>Settings</Link>
              </dt>
              <dd>The organization&rsquo;s name</dd>
            </div>
          ) : null}
        </dl>
      </section>
    </>
  );
}
