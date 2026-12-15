import { Plus, Webhook } from 'lucide-react';

import { button } from '#components/Button/Button.tsx';
import { DeliveryTable } from '#components/DeliveryTable/DeliveryTable.tsx';
import { EmptyState } from '#components/EmptyState/EmptyState.tsx';
import { EndpointTable } from '#components/EndpointTable/EndpointTable.tsx';
import Link from '#components/Link/Link.tsx';
import { PageProblemView } from '#components/ProblemView/ProblemView.tsx';
import { PAGE_SIZES } from '#lib/paging.ts';
import type { OrganizationView } from '#server/dal/organizations.ts';
import { listDeliveries } from '#server/dal/deliveries.ts';
import { listEndpoints } from '#server/dal/endpoints.ts';
import { load } from '#server/dal/pages.ts';
import type { ProjectView } from '#server/dal/projects.ts';
import { can } from '#server/permissions.ts';
import { brand } from '#lib/brand.ts';

import styles from './operations.module.css';

/**
 * The F.6 panels of the project overview (docs/FRONTEND_PLAN.md section 6, design E.10): the first
 * offset page of the endpoints (`page=0&size=20`) and the five most recent dead letters
 * (`status=DEAD_LETTERED&limit=5`). Each panel loads on its own, so a failure shows in its panel
 * only. Endpoint URLs are text; the links come from validated UUIDs.
 */

interface PanelProps {
  readonly organization: OrganizationView;
  readonly project: ProjectView;
}

const endpointCount = (total: number): string => `${new Intl.NumberFormat('en-IN').format(total)} ${total === 1 ? 'endpoint' : 'endpoints'}`;

export async function EndpointsPanel({ organization, project }: PanelProps) {
  const base = `/projects/${project.id}`;
  const canWrite = can(organization.role, 'ENDPOINT_WRITE');
  const loaded = await load((call) => listEndpoints(call, project.id, { page: 0, size: PAGE_SIZES.endpoints }));
  const add = (label: string) => (
    // The endpoints page with its creation form open (design E.10 and E.13).
    <Link href={`${base}/endpoints?new=1`} className={button.primary}>
      <Plus className={button.icon} />
      {label}
    </Link>
  );
  return (
    <section aria-labelledby="project-endpoints" className={styles['section']}>
      <div className={styles['sectionHeader']}>
        <h2 id="project-endpoints">Endpoints</h2>
        {canWrite && loaded.kind === 'ok' && loaded.value.total > 0 ? add('Endpoint') : null}
      </div>
      {loaded.kind === 'problem' ? (
        <PageProblemView problem={loaded.problem} requestId={loaded.requestId} retryHref={base} organizationName={organization.name} headingLevel={2} />
      ) : loaded.value.total === 0 ? (
        <EmptyState
          icon={Webhook}
          title="No endpoints yet"
          text={
            canWrite
              ? `An endpoint is the HTTPS URL ${brand.productName} delivers your events to.`
              : `An endpoint is the HTTPS URL ${brand.productName} delivers your events to. An owner, admin or developer can add one.`
          }
          {...(canWrite ? { action: add('Add an endpoint') } : {})}
        />
      ) : (
        <>
          <EndpointTable
            projectId={project.id}
            compact
            caption="Endpoints"
            captionId="project-endpoints-caption"
            rows={loaded.value.endpoints.map((endpoint) => ({
              id: endpoint.id,
              url: endpoint.url,
              description: endpoint.description,
              enabled: endpoint.enabled,
              createdAt: endpoint.createdAt,
            }))}
          />
          <p>
            <Link href={`${base}/endpoints`}>View all {endpointCount(loaded.value.total)}</Link>
          </p>
        </>
      )}
    </section>
  );
}

export async function RecentDeadLetters({ organization, project }: PanelProps) {
  const base = `/projects/${project.id}`;
  const loaded = await load((call) => listDeliveries(call, project.id, { status: 'DEAD_LETTERED' }, { limit: PAGE_SIZES.recentDeadLetters }));
  const all = `${base}/deliveries?${new URLSearchParams({ limit: String(PAGE_SIZES.deliveries), status: 'DEAD_LETTERED' }).toString()}`;
  return (
    <section aria-labelledby="project-dead-letters" className={styles['section']}>
      <h2 id="project-dead-letters">Recent dead letters</h2>
      {loaded.kind === 'problem' ? (
        <PageProblemView problem={loaded.problem} requestId={loaded.requestId} retryHref={base} organizationName={organization.name} headingLevel={2} />
      ) : loaded.value.deliveries.length === 0 ? (
        <p className={styles['note']}>No dead letters. Deliveries that fail permanently or run out of retries appear here.</p>
      ) : (
        <>
          <DeliveryTable
            projectId={project.id}
            columns="dead-letters"
            caption="Recent dead letters"
            captionId="project-dead-letters-caption"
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
          <p>
            <Link href={all}>View all dead letters</Link>
          </p>
        </>
      )}
    </section>
  );
}
