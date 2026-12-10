import { ScrollText } from 'lucide-react';
import type { Metadata } from 'next';

import { AuditFilters } from '#components/AuditFilters/AuditFilters.tsx';
import { AuditTable } from '#components/AuditTable/AuditTable.tsx';
import { EmptyState } from '#components/EmptyState/EmptyState.tsx';
import { KeysetPager } from '#components/KeysetPager/KeysetPager.tsx';
import Link from '#components/Link/Link.tsx';
import { PageHeader } from '#components/PageHeader/PageHeader.tsx';
import { ForbiddenView, PageProblemView } from '#components/ProblemView/ProblemView.tsx';
import { AUDIT_LIST_FRAGMENT, auditFilterChoices, auditFilterParams, auditFirstPageHref, auditListView, checkAuditQuery } from '#lib/audit-filters.ts';
import type { AuditFilters as Filters } from '#lib/audit-filters.ts';
import type { Query } from '#lib/paging.ts';
import { AUDIT_PAGE_LIMIT, listAuditEvents } from '#server/dal/audit.ts';
import { load, loadOrganization, organizationParam } from '#server/dal/pages.ts';
import { listProjects } from '#server/dal/projects.ts';
import { can } from '#server/permissions.ts';

import styles from './audit.module.css';

type Props = {
  readonly params: Promise<{ organizationId: string }>;
  readonly searchParams: Promise<Query>;
};

export async function generateMetadata({ params }: Props): Promise<Metadata> {
  const loaded = await loadOrganization(await organizationParam(params));
  return { title: loaded.kind === 'ok' ? `Audit log · ${loaded.value.name}` : 'Audit log' };
}

/** A query value as the form shows it again: the first of a repeated parameter, or empty. */
function raw(query: Query, name: string): string {
  const value = query[name];
  return typeof value === 'string' ? value : (value?.[0] ?? '');
}

/**
 * The organization's audit log (docs/FRONTEND_PLAN.md section 6 and F.7 H, design E.19;
 * AUDIT_READ: owners and admins): keyset pages of 50, newest first, with "Next page" and "First
 * page" (decision Q-D5), and an optional project filter whose choices come from `GET …/projects`
 * (decision Q-D6). The filter and paging values are validated before any request: an invalid filter
 * is a field error, a broken page link (`limit`, `cursor`) offers the first page, and neither makes a
 * request. The pager's links return to the list's section. Developers and viewers get the
 * permission page.
 */
export default async function AuditLogPage({ params, searchParams }: Props) {
  const organizationId = await organizationParam(params);
  const loadedOrganization = await loadOrganization(organizationId);
  if (loadedOrganization.kind !== 'ok') {
    return null;
  }
  const organization = loadedOrganization.value;
  const base = `/organizations/${organization.id}`;
  const path = `${base}/audit`;
  if (!can(organization.role, 'AUDIT_READ')) {
    return <ForbiddenView organizationName={organization.name} back={{ href: base, label: 'the overview' }} />;
  }
  const header = (
    <>
      <PageHeader title="Audit log" crumbs={[{ label: organization.name, href: base }, { label: 'Audit log' }]} />
      <p>Every change made in this organization, newest first. Kept for 400 days.</p>
    </>
  );
  const query = await searchParams;
  const { filters, page, fieldErrors, pageLinkInvalid, limit } = checkAuditQuery(query, AUDIT_PAGE_LIMIT);
  const valid: Filters = filters.ok ? filters.value : {};
  const projectsLoaded = await load((call) => listProjects(call, organization.id));
  const projects = projectsLoaded.kind === 'ok' ? projectsLoaded.value : [];
  const { choices, unavailable } = auditFilterChoices(projectsLoaded.kind === 'ok' ? projects : null);
  // The same page again, for "Load the project list again" when the list could not be loaded.
  const retryHref = `${path}?${new URLSearchParams({ limit: String(limit), ...auditFilterParams(valid), ...(page.ok && page.value.cursor !== undefined ? { cursor: page.value.cursor } : {}) }).toString()}`;
  const filterForm = (
    <AuditFilters path={path} limit={limit} projectId={raw(query, 'projectId')} filters={valid} errors={fieldErrors} projects={choices} projectsRetryHref={unavailable ? retryHref : undefined} />
  );
  const firstPageHref = auditFirstPageHref(path, limit, valid);
  const brokenLink = <PageProblemView problem={{ kind: 'invalid-cursor' }} requestId="" retryHref={path} firstPageHref={firstPageHref} headingLevel={2} />;
  if (!filters.ok || !page.ok) {
    // Invalid values reach no backend query: the filter's errors are field errors; a malformed
    // cursor or an out-of-range limit belongs to no field and offers the first page of the valid filter.
    return (
      <>
        {header}
        {filterForm}
        {pageLinkInvalid ? brokenLink : null}
      </>
    );
  }
  const cursor = page.value.cursor;
  const filtered = valid.projectId !== undefined;
  const loaded = await load((call) => listAuditEvents(call, organization.id, { limit, cursor, projectId: valid.projectId }));
  const view = loaded.kind === 'ok' ? auditListView({ empty: loaded.value.events.length === 0, cursor, filtered }) : null;
  const names = new Map(projects.map((project) => [project.id, project.name]));
  return (
    <>
      {header}
      {filterForm}
      <section id={AUDIT_LIST_FRAGMENT.slice(1)} aria-label="Audit events" className={styles['events']}>
        {loaded.kind === 'problem' ? (
          <PageProblemView
            problem={loaded.problem}
            requestId={loaded.requestId}
            retryHref={path}
            firstPageHref={firstPageHref}
            organizationName={organization.name}
            back={{ href: base, label: 'the overview' }}
            headingLevel={2}
          />
        ) : view === 'page-link-invalid' ? (
          // A cursor past the end of the list, filtered or not: the first page of the same filter.
          brokenLink
        ) : view === 'filtered-empty' ? (
          <p>
            No changes match these filters. <Link href={`${path}?${new URLSearchParams({ limit: String(limit) }).toString()}`}>Clear filters</Link>
          </p>
        ) : view === 'empty' ? (
          // Design E.19's empty state; D.16's anatomy adds its one sentence (F.7 section O).
          <EmptyState icon={ScrollText} title="No changes recorded yet" text="Changes made in this organization appear here." />
        ) : (
          <>
            <AuditTable
              rows={loaded.value.events.map((event) => ({
                id: event.id,
                action: event.action,
                targetType: event.targetType,
                targetId: event.targetId,
                project: event.projectId === null ? null : { id: event.projectId, name: names.get(event.projectId) ?? null },
                actor: event.actor,
                details: event.details,
                requestId: event.requestId,
                createdAt: event.createdAt,
              }))}
            />
            <KeysetPager
              label="Pagination"
              path={path}
              limit={limit}
              cursor={cursor}
              nextCursor={loaded.value.nextCursor}
              filters={auditFilterParams(valid)}
              fragment={AUDIT_LIST_FRAGMENT}
              summary={`Showing ${loaded.value.events.length} ${loaded.value.events.length === 1 ? 'event' : 'events'}`}
            />
          </>
        )}
      </section>
    </>
  );
}
