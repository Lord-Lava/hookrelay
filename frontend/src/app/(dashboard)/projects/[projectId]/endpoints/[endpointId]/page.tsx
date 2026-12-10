import type { Metadata } from 'next';

import { CopyButton } from '#components/CopyButton/CopyButton.tsx';
import { DeleteEndpointButton } from '#components/DeleteEndpointButton/DeleteEndpointButton.tsx';
import { EndpointDetailsForm } from '#components/EndpointDetailsForm/EndpointDetailsForm.tsx';
import { EndpointStateControl } from '#components/EndpointStateControl/EndpointStateControl.tsx';
import Link from '#components/Link/Link.tsx';
import { NoValue } from '#components/NoValue/NoValue.tsx';
import { OffsetPager, offsetHref } from '#components/OffsetPager/OffsetPager.tsx';
import { PageHeader } from '#components/PageHeader/PageHeader.tsx';
import { PageStatusProvider, PageStatusRegion } from '#components/PageStatus/PageStatus.tsx';
import { PageProblemView } from '#components/ProblemView/ProblemView.tsx';
import { RelativeTime } from '#components/RelativeTime/RelativeTime.tsx';
import { RotateSecretPanel } from '#components/RotateSecretPanel/RotateSecretPanel.tsx';
import { StatusBadge } from '#components/StatusBadge/StatusBadge.tsx';
import { SubscriptionList } from '#components/SubscriptionList/SubscriptionList.tsx';
import { endpointStateLabel } from '#lib/labels.ts';
import { isBeyondLastPage, lastPage, PAGE_SIZES, parseOffsetPage } from '#lib/paging.ts';
import type { Query } from '#lib/paging.ts';
import { load, orNotFound } from '#server/dal/pages.ts';
import { loadProjectContext, projectParam } from '#server/dal/project-pages.ts';
import { loadEndpoint, uuidSegment } from '#server/dal/resource-pages.ts';
import { listSubscriptions } from '#server/dal/subscriptions.ts';
import { can } from '#server/permissions.ts';

import styles from '../../operations.module.css';
import {
  deleteEndpointAction,
  rotateSecretAction,
  setEndpointStateAction,
  subscribeAction,
  unsubscribeAction,
  updateEndpointAction,
} from './actions.ts';

type Params = Promise<{ projectId: string; endpointId: string }>;
type Props = { readonly params: Params; readonly searchParams: Promise<Query> };

async function endpointOf(params: Params) {
  const projectId = await projectParam(params);
  const id = uuidSegment((await params).endpointId);
  const project = await loadProjectContext(projectId);
  return { project, endpoint: project.kind === 'ok' ? orNotFound(await loadEndpoint(projectId, id)) : null };
}

export async function generateMetadata({ params }: Props): Promise<Metadata> {
  const { project, endpoint } = await endpointOf(params);
  if (project.kind !== 'ok' || endpoint?.kind !== 'ok') {
    return { title: 'Endpoint' };
  }
  return { title: `${endpoint.value.description ?? endpoint.value.url} · ${project.value.project.name} · ${project.value.organization.name}` };
}

const count = (total: number): string => `${new Intl.NumberFormat('en-IN').format(total)} ${total === 1 ? 'subscription' : 'subscriptions'}`;

/**
 * One endpoint (docs/FRONTEND_PLAN.md section 6, design E.15; ENDPOINT_READ, every member;
 * changes: ENDPOINT_WRITE, owners, admins and developers): its state, URL (text, never a link), ID
 * and times; the details form; the subscriptions as offset pages of 50 with `page` and `size`
 * always sent; rotation, whose secret is shown once; and deletion in the danger zone. Viewers see
 * everything as text, without a form or a control. Another project's endpoint is "not found".
 */
export default async function EndpointPage({ params, searchParams }: Props) {
  const { project: loadedProject, endpoint: loaded } = await endpointOf(params);
  if (loadedProject.kind !== 'ok' || loaded === null) {
    return null;
  }
  const { organization, project } = loadedProject.value;
  const base = `/projects/${project.id}`;
  const crumbs = [
    { label: organization.name, href: `/organizations/${organization.id}` },
    { label: project.name, href: base },
    { label: 'Endpoints', href: `${base}/endpoints` },
  ];
  if (loaded.kind === 'problem') {
    return (
      <>
        <PageHeader title="Endpoint" crumbs={crumbs} />
        <PageProblemView problem={loaded.problem} requestId={loaded.requestId} retryHref={`${base}/endpoints`} organizationName={organization.name} headingLevel={2} />
      </>
    );
  }
  const endpoint = loaded.value;
  const path = `${base}/endpoints/${endpoint.id}`;
  const title = endpoint.description ?? endpoint.url;
  const canWrite = can(organization.role, 'ENDPOINT_WRITE');
  const query = await searchParams;
  const paging = parseOffsetPage(query, { defaultSize: PAGE_SIZES.subscriptions });
  const subscriptions = paging.ok ? await load((call) => listSubscriptions(call, project.id, endpoint.id, paging.value)) : null;
  const firstSubscriptions = `${offsetHref(path, 0, PAGE_SIZES.subscriptions)}#subscriptions`;
  return (
    <PageStatusProvider>
      <PageHeader
        title={title}
        crumbs={[...crumbs, { label: title }]}
        meta={
          <div className={styles['section']}>
            <div className={styles['meta']}>
              <StatusBadge status={endpointStateLabel(endpoint.enabled)} />
              <span className={styles['mono']}>{endpoint.url}</span>
            </div>
            <div className={styles['meta']}>
              <span>
                Endpoint ID <span className={styles['mono']}>{endpoint.id}</span>
              </span>
              <CopyButton value={endpoint.id} label="Copy endpoint ID" />
            </div>
            <p>
              Created <RelativeTime dateTime={endpoint.createdAt} variant="detail" />
              {endpoint.updatedAt === null ? null : (
                <>
                  {' · '}Updated <RelativeTime dateTime={endpoint.updatedAt} variant="detail" />
                </>
              )}
            </p>
            <p>
              <Link href={`${base}/deliveries?${new URLSearchParams({ limit: String(PAGE_SIZES.deliveries), endpointId: endpoint.id }).toString()}`}>
                View deliveries to this endpoint
              </Link>
            </p>
          </div>
        }
        {...(canWrite ? { action: <EndpointStateControl enabled={endpoint.enabled} url={endpoint.url} action={setEndpointStateAction} /> } : {})}
      />
      <PageStatusRegion />
      <section aria-labelledby="endpoint-details" className={styles['section']}>
        <h2 id="endpoint-details">Details</h2>
        {canWrite ? (
          <EndpointDetailsForm url={endpoint.url} description={endpoint.description} action={updateEndpointAction} />
        ) : (
          <dl className={styles['details']}>
            <dt>Endpoint URL</dt>
            <dd className={styles['mono']}>{endpoint.url}</dd>
            <dt>Description</dt>
            <dd>{endpoint.description ?? <NoValue text="No description" />}</dd>
          </dl>
        )}
      </section>
      <section id="subscriptions" aria-labelledby="endpoint-subscriptions" className={styles['section']}>
        <h2 id="endpoint-subscriptions">Subscriptions</h2>
        {subscriptions === null ? (
          <PageProblemView problem={{ kind: 'invalid-cursor' }} requestId="" retryHref={path} firstPageHref={firstSubscriptions} headingLevel={2} />
        ) : subscriptions.kind === 'problem' ? (
          <PageProblemView problem={subscriptions.problem} requestId={subscriptions.requestId} retryHref={path} firstPageHref={firstSubscriptions} organizationName={organization.name} headingLevel={2} />
        ) : paging.ok && isBeyondLastPage(paging.value.page, paging.value.size, subscriptions.value.total) ? (
          <p>
            This page is past the last page of the list.{' '}
            <Link href={`${offsetHref(path, lastPage(subscriptions.value.total, paging.value.size), paging.value.size)}#subscriptions`}>Go to the last page</Link>
          </p>
        ) : (
          <SubscriptionList
            canWrite={canWrite}
            subscribe={subscribeAction}
            unsubscribe={unsubscribeAction}
            rows={subscriptions.value.subscriptions.map((subscription) => ({ id: subscription.id, eventType: subscription.eventType, createdAt: subscription.createdAt }))}
          >
            {subscriptions.value.total === 0 ? null : (
              <OffsetPager
                path={path}
                page={subscriptions.value.page}
                size={subscriptions.value.size}
                total={subscriptions.value.total}
                summary={count(subscriptions.value.total)}
                label="Subscription pages"
                fragment="#subscriptions"
              />
            )}
          </SubscriptionList>
        )}
      </section>
      {canWrite ? (
        <>
          <RotateSecretPanel url={endpoint.url} action={rotateSecretAction} />
          <section aria-labelledby="endpoint-danger-zone" className={styles['dangerZone']}>
            <h3 id="endpoint-danger-zone">Danger zone</h3>
            <div className={styles['dangerRow']}>
              <p>Delete this endpoint</p>
              <DeleteEndpointButton url={endpoint.url} action={deleteEndpointAction} />
            </div>
          </section>
        </>
      ) : null}
    </PageStatusProvider>
  );
}
