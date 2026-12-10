import type { Metadata } from 'next';

import { CopyButton } from '#components/CopyButton/CopyButton.tsx';
import { DeliveryTable } from '#components/DeliveryTable/DeliveryTable.tsx';
import { JsonText } from '#components/JsonText/JsonText.tsx';
import { KeysetPager } from '#components/KeysetPager/KeysetPager.tsx';
import { PageHeader } from '#components/PageHeader/PageHeader.tsx';
import { PageProblemView } from '#components/ProblemView/ProblemView.tsx';
import { RelativeTime } from '#components/RelativeTime/RelativeTime.tsx';
import { PAGE_SIZES, parseKeysetPage } from '#lib/paging.ts';
import type { Query } from '#lib/paging.ts';
import { listEventDeliveries } from '#server/dal/deliveries.ts';
import { eventDataPreview } from '#server/dal/events.ts';
import { load, orNotFound } from '#server/dal/pages.ts';
import { loadProjectContext, projectParam } from '#server/dal/project-pages.ts';
import { loadEvent, uuidSegment } from '#server/dal/resource-pages.ts';
import { eventDataPath } from '#server/event-data.ts';

import styles from '../../operations.module.css';

type Params = Promise<{ projectId: string; eventId: string }>;
type Props = { readonly params: Params; readonly searchParams: Promise<Query> };

async function eventOf(params: Params) {
  const projectId = await projectParam(params);
  const id = uuidSegment((await params).eventId);
  const project = await loadProjectContext(projectId);
  return { project, event: project.kind === 'ok' ? orNotFound(await loadEvent(projectId, id)) : null };
}

export async function generateMetadata({ params }: Props): Promise<Metadata> {
  const { project, event } = await eventOf(params);
  if (project.kind !== 'ok' || event?.kind !== 'ok') {
    return { title: 'Event' };
  }
  return { title: `Event ${event.value.eventType} · ${project.value.project.name} · ${project.value.organization.name}` };
}

/**
 * One event (docs/FRONTEND_PLAN.md section 6 and F.6 H.2 and H.3, design E.18; EVENT_READ and
 * DELIVERY_READ, every member): its type, ID, acceptance time and idempotency key, its data as text
 * with every number's digits ({@link JsonText}: a text child of `<pre><code>`, nothing rendered as
 * markup, links or Markdown; at most its first 64 KiB with the page, the rest from the event's data
 * route), and its deliveries as keyset pages of 20. Another project's event, and
 * one the retention job deleted, are "not found".
 */
export default async function EventPage({ params, searchParams }: Props) {
  const { project: loadedProject, event: loaded } = await eventOf(params);
  if (loadedProject.kind !== 'ok' || loaded === null) {
    return null;
  }
  const { organization, project } = loadedProject.value;
  const base = `/projects/${project.id}`;
  // Design E.18: "… / Events / <first 8 characters>"; there is no list of events, so "Events" is text.
  const crumbs = [
    { label: organization.name, href: `/organizations/${organization.id}` },
    { label: project.name, href: base },
    { label: 'Events' },
  ];
  if (loaded.kind === 'problem') {
    return (
      <>
        <PageHeader title="Event" crumbs={crumbs} />
        <PageProblemView problem={loaded.problem} requestId={loaded.requestId} retryHref={`${base}/deliveries`} organizationName={organization.name} headingLevel={2} />
      </>
    );
  }
  const event = loaded.value;
  const path = `${base}/events/${event.id}`;
  const page = parseKeysetPage(await searchParams, { defaultLimit: PAGE_SIZES.eventDeliveries });
  const deliveries = page.ok ? await load((call) => listEventDeliveries(call, project.id, event.id, page.value)) : null;
  const firstPage = `${path}?${new URLSearchParams({ limit: String(PAGE_SIZES.eventDeliveries) }).toString()}#event-deliveries`;
  return (
    <>
      <PageHeader
        title={`Event ${event.eventType}`}
        crumbs={[...crumbs, { label: event.id.slice(0, 8) }]}
        meta={
          <div className={styles['section']}>
            <div className={styles['meta']}>
              <span>
                Event ID <span className={styles['mono']}>{event.id}</span>
              </span>
              <CopyButton value={event.id} label="Copy event ID" />
            </div>
            <div className={styles['meta']}>
              <span>
                Accepted <RelativeTime dateTime={event.createdAt} variant="detail" />
              </span>
              {event.idempotencyKey === null ? null : (
                <>
                  <span>
                    Idempotency key <span className={styles['mono']}>{event.idempotencyKey}</span>
                  </span>
                  <CopyButton value={event.idempotencyKey} label="Copy idempotency key" />
                </>
              )}
            </div>
          </div>
        }
      />
      <section aria-labelledby="event-data" className={styles['section']}>
        <h2 id="event-data">Data</h2>
        <JsonText
          {...eventDataPreview(event)}
          dataHref={eventDataPath(project.id, event.id)}
          downloadHref={eventDataPath(project.id, event.id, true)}
          fileName={`event-${event.id}.json`}
        />
      </section>
      <section id="event-deliveries" aria-labelledby="event-deliveries-heading" className={styles['section']}>
        <h2 id="event-deliveries-heading">Deliveries of this event</h2>
        {deliveries === null ? (
          <PageProblemView problem={{ kind: 'invalid-cursor' }} requestId="" retryHref={path} firstPageHref={firstPage} headingLevel={2} />
        ) : deliveries.kind === 'problem' ? (
          <PageProblemView problem={deliveries.problem} requestId={deliveries.requestId} retryHref={path} firstPageHref={firstPage} organizationName={organization.name} headingLevel={2} />
        ) : deliveries.value.deliveries.length === 0 ? (
          <p className={styles['note']}>No deliveries: no endpoint was subscribed to this event type when it arrived.</p>
        ) : (
          <>
            <DeliveryTable
              projectId={project.id}
              columns="event"
              caption="Deliveries of this event"
              captionId="event-deliveries-caption"
              rows={deliveries.value.deliveries.map((delivery) => ({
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
              limit={page.ok ? page.value.limit : PAGE_SIZES.eventDeliveries}
              cursor={page.ok ? page.value.cursor : undefined}
              nextCursor={deliveries.value.nextCursor}
              fragment="#event-deliveries"
              summary={`Showing ${deliveries.value.deliveries.length} ${deliveries.value.deliveries.length === 1 ? 'delivery' : 'deliveries'}`}
            />
          </>
        )}
      </section>
    </>
  );
}
