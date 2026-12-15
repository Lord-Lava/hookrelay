import { Webhook } from 'lucide-react';
import type { Metadata } from 'next';

import { Banner } from '#components/Banner/Banner.tsx';
import { button } from '#components/Button/Button.tsx';
import { CreateEndpointForm } from '#components/CreateEndpointForm/CreateEndpointForm.tsx';
import { EmptyState } from '#components/EmptyState/EmptyState.tsx';
import { EndpointTable } from '#components/EndpointTable/EndpointTable.tsx';
import Link from '#components/Link/Link.tsx';
import { OffsetPager, offsetHref } from '#components/OffsetPager/OffsetPager.tsx';
import { PageHeader } from '#components/PageHeader/PageHeader.tsx';
import { PageStatusProvider, PageStatusRegion } from '#components/PageStatus/PageStatus.tsx';
import { PageProblemView } from '#components/ProblemView/ProblemView.tsx';
import { isBeyondLastPage, lastPage, PAGE_SIZES, parseOffsetPage } from '#lib/paging.ts';
import type { Query } from '#lib/paging.ts';
import { listEndpoints } from '#server/dal/endpoints.ts';
import { load } from '#server/dal/pages.ts';
import { loadProjectContext, projectParam } from '#server/dal/project-pages.ts';
import { can } from '#server/permissions.ts';
import { brand } from '#lib/brand.ts';

import styles from '../operations.module.css';
import { createEndpointAction } from './actions.ts';

type Props = {
  readonly params: Promise<{ projectId: string }>;
  readonly searchParams: Promise<Query>;
};

export async function generateMetadata({ params }: Props): Promise<Metadata> {
  const loaded = await loadProjectContext(await projectParam(params));
  return { title: loaded.kind === 'ok' ? `Endpoints · ${loaded.value.project.name} · ${loaded.value.organization.name}` : 'Endpoints' };
}

const count = (total: number): string => `${new Intl.NumberFormat('en-IN').format(total)} ${total === 1 ? 'endpoint' : 'endpoints'}`;

/**
 * A project's endpoints (docs/FRONTEND_PLAN.md section 6 and F.6 H.1, design E.13 and E.14;
 * ENDPOINT_READ, every member; creating: ENDPOINT_WRITE, owners, admins and developers): offset
 * pages of 20 with "Page N of M" from the total, `page` and `size` validated before the request
 * and always sent; a page beyond the last renders a link to the last page instead of an empty
 * table. Creation shows the signing secret once, from its Server Action's result.
 */
export default async function EndpointsPage({ params, searchParams }: Props) {
  const loadedProject = await loadProjectContext(await projectParam(params));
  if (loadedProject.kind !== 'ok') {
    return null;
  }
  const { organization, project } = loadedProject.value;
  const path = `/projects/${project.id}/endpoints`;
  const query = await searchParams;
  const canWrite = can(organization.role, 'ENDPOINT_WRITE');
  const title = 'Endpoints';
  const crumbs = [
    { label: organization.name, href: `/organizations/${organization.id}` },
    { label: project.name, href: `/projects/${project.id}` },
    { label: 'Endpoints' },
  ];
  const firstPageHref = offsetHref(path, 0, PAGE_SIZES.endpoints);
  const paging = parseOffsetPage(query, { defaultSize: PAGE_SIZES.endpoints });
  if (!paging.ok) {
    return (
      <>
        <PageHeader title={title} crumbs={crumbs} />
        <PageProblemView problem={{ kind: 'invalid-cursor' }} requestId="" retryHref={path} firstPageHref={firstPageHref} headingLevel={2} />
      </>
    );
  }
  const { page, size } = paging.value;
  const loaded = await load((call) => listEndpoints(call, project.id, { page, size }));
  const deleted = query['deleted'] === '1';
  // A page past the last one links to the last page; an empty project (page 0) shows the empty state.
  const beyond = loaded.kind === 'ok' && isBeyondLastPage(page, size, loaded.value.total);
  const empty = loaded.kind === 'ok' && loaded.value.total === 0 && page === 0;
  const list =
    loaded.kind === 'problem' ? (
      <PageProblemView problem={loaded.problem} requestId={loaded.requestId} retryHref={path} firstPageHref={firstPageHref} organizationName={organization.name} headingLevel={2} />
    ) : (
      <section id="endpoint-list" aria-label="Endpoint list" className={styles['section']}>
        <PageStatusRegion />
        {deleted ? (
          <Banner tone="success" role="status">
            <p>Endpoint deleted. Queued deliveries to it were cancelled.</p>
          </Banner>
        ) : null}
        {empty ? null : beyond ? (
          <p>
            This page is past the last page of the list.{' '}
            <Link href={offsetHref(path, lastPage(loaded.value.total, size), size)} className={button.secondary}>
              Go to the last page
            </Link>
          </p>
        ) : (
          <>
            <EndpointTable
              projectId={project.id}
              rows={loaded.value.endpoints.map((endpoint) => ({
                id: endpoint.id,
                url: endpoint.url,
                description: endpoint.description,
                enabled: endpoint.enabled,
                createdAt: endpoint.createdAt,
              }))}
            />
            <OffsetPager path={path} page={page} size={size} total={loaded.value.total} summary={count(loaded.value.total)} label="Pagination" fragment="#endpoint-list" />
          </>
        )}
      </section>
    );
  if (canWrite) {
    return (
      <PageStatusProvider>
        <CreateEndpointForm title={title} crumbs={crumbs} projectId={project.id} action={createEndpointAction} empty={empty} initiallyOpen={query['new'] === '1'}>
          {list}
        </CreateEndpointForm>
      </PageStatusProvider>
    );
  }
  return (
    <PageStatusProvider>
      <PageHeader title={title} crumbs={crumbs} />
      {list}
      {empty ? (
        <EmptyState icon={Webhook} title="No endpoints yet" text={`An endpoint is the HTTPS URL ${brand.productName} delivers your events to. An owner, admin or developer can add one.`} />
      ) : null}
    </PageStatusProvider>
  );
}
