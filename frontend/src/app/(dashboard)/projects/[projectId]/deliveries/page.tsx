import { Send } from 'lucide-react';
import type { Metadata } from 'next';

import { button } from '#components/Button/Button.tsx';
import { DeliveryFilters } from '#components/DeliveryFilters/DeliveryFilters.tsx';
import type { EndpointChoice } from '#components/DeliveryFilters/DeliveryFilters.tsx';
import { DeliveryTable } from '#components/DeliveryTable/DeliveryTable.tsx';
import { EmptyState } from '#components/EmptyState/EmptyState.tsx';
import { KeysetPager } from '#components/KeysetPager/KeysetPager.tsx';
import Link from '#components/Link/Link.tsx';
import { PageHeader } from '#components/PageHeader/PageHeader.tsx';
import { PageProblemView } from '#components/ProblemView/ProblemView.tsx';
import { activeFilterCount, filterParams, parseDeliveryFilters } from '#lib/delivery-filters.ts';
import type { DeliveryFilters as Filters } from '#lib/delivery-filters.ts';
import { PAGE_SIZES, parseKeysetPage, single } from '#lib/paging.ts';
import type { Query } from '#lib/paging.ts';
import { listDeliveries } from '#server/dal/deliveries.ts';
import { listEndpoints } from '#server/dal/endpoints.ts';
import { load } from '#server/dal/pages.ts';
import { loadProjectContext, projectParam } from '#server/dal/project-pages.ts';

import styles from '../operations.module.css';

type Props = {
  readonly params: Promise<{ projectId: string }>;
  readonly searchParams: Promise<Query>;
};

export async function generateMetadata({ params }: Props): Promise<Metadata> {
  const loaded = await loadProjectContext(await projectParam(params));
  return { title: loaded.kind === 'ok' ? `Deliveries · ${loaded.value.project.name} · ${loaded.value.organization.name}` : 'Deliveries' };
}

/** A query value as the form shows it again: the first of a repeated parameter, or empty. */
function raw(query: Query, name: string): string {
  const value = query[name];
  return typeof value === 'string' ? value : (value?.[0] ?? '');
}

/**
 * A project's deliveries (docs/FRONTEND_PLAN.md section 6 and F.6 H.1, design E.16 and E.24;
 * DELIVERY_READ, every member): filters by status ("Dead-lettered" is the dead-letter view),
 * endpoint (choices from `GET …/endpoints?page=0&size=100`, decision Q-D6) and created range, as
 * keyset pages of 20 with "Next page" and "First page" (decision Q-D5). Every filter and paging
 * value is validated before any request; an invalid one is a field error, not a request.
 */
export default async function DeliveriesPage({ params, searchParams }: Props) {
  const loadedProject = await loadProjectContext(await projectParam(params));
  if (loadedProject.kind !== 'ok') {
    return null;
  }
  const { organization, project } = loadedProject.value;
  const path = `/projects/${project.id}/deliveries`;
  const query = await searchParams;
  const title = 'Deliveries';
  const crumbs = [
    { label: organization.name, href: `/organizations/${organization.id}` },
    { label: project.name, href: `/projects/${project.id}` },
    { label: 'Deliveries' },
  ];
  const filters = parseDeliveryFilters(query);
  const page = parseKeysetPage(query, { defaultLimit: PAGE_SIZES.deliveries });
  const limit = page.ok ? page.value.limit : PAGE_SIZES.deliveries;
  const errors = { ...(filters.ok ? {} : filters.errors), ...(page.ok ? {} : page.errors) };
  const valid: Filters = filters.ok ? filters.value : {};
  const choices = await load((call) => listEndpoints(call, project.id, { page: 0, size: PAGE_SIZES.endpointChoices }));
  const endpoints: readonly EndpointChoice[] | null =
    choices.kind === 'ok' && choices.value.total <= PAGE_SIZES.endpointChoices ? choices.value.endpoints.map((endpoint) => ({ id: endpoint.id, url: endpoint.url })) : null;
  const values = { status: raw(query, 'status'), endpointId: raw(query, 'endpointId'), createdAfter: raw(query, 'createdAfter'), createdBefore: raw(query, 'createdBefore') };
  const filterForm = (
    <DeliveryFilters path={path} limit={limit} values={values} errors={errors} endpoints={endpoints} activeCount={activeFilterCount(valid)} />
  );
  const firstPageHref = `${path}?${new URLSearchParams({ limit: String(limit), ...filterParams(valid) }).toString()}`;
  if (!filters.ok || !page.ok) {
    // Invalid values reach no backend query: the form shows them with their errors (H.1). A
    // malformed cursor alone offers the first page of the same filters.
    const cursorOnly = filters.ok && single(query, 'cursor') !== undefined && Object.keys(errors).every((name) => name === 'cursor');
    return (
      <>
        <PageHeader title={title} crumbs={crumbs} />
        {filterForm}
        {cursorOnly ? <PageProblemView problem={{ kind: 'invalid-cursor' }} requestId="" retryHref={path} firstPageHref={firstPageHref} headingLevel={2} /> : null}
      </>
    );
  }
  const cursor = page.value.cursor;
  const loaded = await load((call) => listDeliveries(call, project.id, valid, { limit, cursor }));
  const filtered = activeFilterCount(valid) > 0;
  return (
    <>
      <PageHeader title={title} crumbs={crumbs} />
      {filterForm}
      <section aria-label="Delivery list" className={styles['section']}>
        {loaded.kind === 'problem' ? (
          <PageProblemView problem={loaded.problem} requestId={loaded.requestId} retryHref={path} firstPageHref={firstPageHref} organizationName={organization.name} headingLevel={2} />
        ) : loaded.value.deliveries.length === 0 && cursor === undefined && !filtered ? (
          <EmptyState
            icon={Send}
            title="No deliveries yet"
            text="Deliveries appear when an event arrives for a subscribed endpoint."
            action={
              <Link href={`/projects/${project.id}/endpoints`} className={button.primary}>
                Go to endpoints
              </Link>
            }
          />
        ) : loaded.value.deliveries.length === 0 ? (
          <p>
            No deliveries match these filters. <Link href={`${path}?${new URLSearchParams({ limit: String(limit) }).toString()}`}>Clear filters</Link>
          </p>
        ) : (
          <>
            <DeliveryTable
              projectId={project.id}
              caption="Deliveries, newest first"
              captionId="deliveries-caption"
              rows={loaded.value.deliveries.map((delivery) => ({
                id: delivery.id,
                status: delivery.status,
                destinationUrl: delivery.destinationUrl,
                attemptCount: delivery.attemptCount,
                lastErrorCode: delivery.lastErrorCode,
                nextAttemptAt: delivery.nextAttemptAt,
                terminalAt: delivery.terminalAt,
                createdAt: delivery.createdAt,
              }))}
            />
            <KeysetPager
              label="Pagination"
              path={path}
              limit={limit}
              cursor={cursor}
              nextCursor={loaded.value.nextCursor}
              filters={filterParams(valid)}
              summary={`Showing ${loaded.value.deliveries.length} ${loaded.value.deliveries.length === 1 ? 'delivery' : 'deliveries'}`}
            />
          </>
        )}
      </section>
    </>
  );
}
