import type { Metadata } from 'next';

import { AttemptTimeline } from '#components/AttemptTimeline/AttemptTimeline.tsx';
import { CopyButton } from '#components/CopyButton/CopyButton.tsx';
import { CycleList } from '#components/CycleList/CycleList.tsx';
import { ErrorCode } from '#components/ErrorCode/ErrorCode.tsx';
import { KeysetPager } from '#components/KeysetPager/KeysetPager.tsx';
import Link from '#components/Link/Link.tsx';
import { NoValue } from '#components/NoValue/NoValue.tsx';
import { PageHeader } from '#components/PageHeader/PageHeader.tsx';
import { PageProblemView } from '#components/ProblemView/ProblemView.tsx';
import { RelativeTime } from '#components/RelativeTime/RelativeTime.tsx';
import { ReplayForm } from '#components/ReplayForm/ReplayForm.tsx';
import { StatusBadge } from '#components/StatusBadge/StatusBadge.tsx';
import { deliveryStatusLabel } from '#lib/labels.ts';
import { PAGE_SIZES, parseKeysetPage } from '#lib/paging.ts';
import type { KeysetPage, Query } from '#lib/paging.ts';
import { listAttempts, listCycles } from '#server/dal/deliveries.ts';
import { load, orNotFound } from '#server/dal/pages.ts';
import { loadProjectContext, projectParam } from '#server/dal/project-pages.ts';
import { loadDelivery, uuidSegment } from '#server/dal/resource-pages.ts';
import { can } from '#server/permissions.ts';

import styles from '../../operations.module.css';
import { replayDeliveryAction } from './actions.ts';

type Params = Promise<{ projectId: string; deliveryId: string }>;
type Props = { readonly params: Params; readonly searchParams: Promise<Query> };

async function deliveryOf(params: Params) {
  const projectId = await projectParam(params);
  const id = uuidSegment((await params).deliveryId);
  const project = await loadProjectContext(projectId);
  return { project, delivery: project.kind === 'ok' ? orNotFound(await loadDelivery(projectId, id)) : null };
}

export async function generateMetadata({ params }: Props): Promise<Metadata> {
  const { project, delivery } = await deliveryOf(params);
  if (project.kind !== 'ok' || delivery?.kind !== 'ok') {
    return { title: 'Delivery' };
  }
  return { title: `Delivery ${delivery.value.id.slice(0, 8)} · ${project.value.project.name} · ${project.value.organization.name}` };
}

/** The two lists of the page page apart: `attemptsCursor` and `cyclesCursor`, each with its own limit. */
const ATTEMPTS = { defaultLimit: PAGE_SIZES.attempts, limitParam: 'attemptsLimit', cursorParam: 'attemptsCursor' } as const;
const CYCLES = { defaultLimit: PAGE_SIZES.cycles, limitParam: 'cyclesLimit', cursorParam: 'cyclesCursor' } as const;

/** The other list's position, carried by this list's links so that paging one keeps the other. */
function otherList(page: KeysetPage, params: { readonly limitParam: string; readonly cursorParam: string }): Record<string, string> {
  return page.cursor === undefined ? {} : { [params.limitParam]: String(page.limit), [params.cursorParam]: page.cursor };
}

/**
 * One delivery (docs/FRONTEND_PLAN.md section 6 and F.6 H.4, design E.17; DELIVERY_READ, every
 * member; replay: DELIVERY_REPLAY, owners, admins and developers): its state, destination (text,
 * never a link), event, cycle and error code with the legend; the replay form for a dead-lettered
 * delivery only, with an idempotency key generated for this render; its attempts and cycles as
 * keyset pages of 50, `limit` always sent. Another project's delivery is "not found".
 */
export default async function DeliveryPage({ params, searchParams }: Props) {
  const { project: loadedProject, delivery: loaded } = await deliveryOf(params);
  if (loadedProject.kind !== 'ok' || loaded === null) {
    return null;
  }
  const { organization, project } = loadedProject.value;
  const base = `/projects/${project.id}`;
  const crumbs = [
    { label: organization.name, href: `/organizations/${organization.id}` },
    { label: project.name, href: base },
    { label: 'Deliveries', href: `${base}/deliveries` },
  ];
  if (loaded.kind === 'problem') {
    return (
      <>
        <PageHeader title="Delivery" crumbs={crumbs} />
        <PageProblemView problem={loaded.problem} requestId={loaded.requestId} retryHref={`${base}/deliveries`} organizationName={organization.name} headingLevel={2} />
      </>
    );
  }
  const delivery = loaded.value;
  const path = `${base}/deliveries/${delivery.id}`;
  const query = await searchParams;
  const attemptsPage = parseKeysetPage(query, ATTEMPTS);
  const cyclesPage = parseKeysetPage(query, CYCLES);
  const [attempts, cycles] = await Promise.all([
    attemptsPage.ok ? load((call) => listAttempts(call, project.id, delivery.id, attemptsPage.value)) : null,
    cyclesPage.ok ? load((call) => listCycles(call, project.id, delivery.id, cyclesPage.value)) : null,
  ]);
  const canReplay = can(organization.role, 'DELIVERY_REPLAY');
  const numbers = new Intl.NumberFormat('en-IN');
  const firstAttempts = `${path}?${new URLSearchParams({ attemptsLimit: String(PAGE_SIZES.attempts) }).toString()}#attempts`;
  const firstCycles = `${path}?${new URLSearchParams({ cyclesLimit: String(PAGE_SIZES.cycles) }).toString()}#cycles`;
  const title = `Delivery ${delivery.id.slice(0, 8)}…`;
  return (
    <>
      <PageHeader
        title={title}
        crumbs={[...crumbs, { label: delivery.id.slice(0, 8) }]}
        meta={
          <div className={styles['meta']}>
            <StatusBadge status={deliveryStatusLabel(delivery.status)} />
            <span>
              Delivery ID <span className={styles['mono']}>{delivery.id}</span>
            </span>
            <CopyButton value={delivery.id} label="Copy delivery ID" />
          </div>
        }
      />
      <section aria-label="Summary" className={styles['section']}>
        <dl className={styles['details']}>
          <dt>Destination</dt>
          <dd className={styles['mono']}>{delivery.destinationUrl}</dd>
          <dt>Event</dt>
          <dd>
            <Link href={`${base}/events/${delivery.eventId}`}>
              <span className={styles['mono']}>{delivery.eventId.slice(0, 8)}…</span>
              <span className="visuallyHidden"> event {delivery.eventId}</span>
            </Link>
          </dd>
          <dt>Endpoint</dt>
          <dd>
            <Link href={`${base}/endpoints/${delivery.endpointId}`}>
              <span className={styles['mono']}>{delivery.endpointId.slice(0, 8)}…</span>
              <span className="visuallyHidden"> endpoint {delivery.endpointId}</span>
            </Link>
          </dd>
          <dt>Cycle</dt>
          <dd>{numbers.format(delivery.cycleNumber)} (cycle 0 is the original delivery; each replay adds one)</dd>
          <dt>Attempts</dt>
          <dd>
            {numbers.format(delivery.cycleAttemptCount)} in this cycle of at most {numbers.format(delivery.maxAttempts)} · {numbers.format(delivery.attemptCount)} in
            total
          </dd>
          <dt>Last error</dt>
          <dd>{delivery.lastErrorCode === null ? <NoValue text="None" /> : <ErrorCode code={delivery.lastErrorCode} inline />}</dd>
          {delivery.nextAttemptAt === null ? null : (
            <>
              <dt>Next attempt</dt>
              <dd>
                <RelativeTime dateTime={delivery.nextAttemptAt} variant="detail" />
              </dd>
            </>
          )}
          {delivery.terminalAt === null ? null : (
            <>
              <dt>Finished</dt>
              <dd>
                <RelativeTime dateTime={delivery.terminalAt} variant="detail" />
              </dd>
            </>
          )}
          <dt>Cycle deadline</dt>
          <dd>
            <RelativeTime dateTime={delivery.cycleDeadline} variant="detail" />
          </dd>
          <dt>Created</dt>
          <dd>
            <RelativeTime dateTime={delivery.createdAt} variant="detail" />
          </dd>
        </dl>
      </section>
      {canReplay ? (
        <ReplayForm
          replayable={delivery.status === 'DEAD_LETTERED'}
          idempotencyKey={crypto.randomUUID()}
          deliveryId={delivery.id}
          destinationUrl={delivery.destinationUrl}
          endpointHref={`${base}/endpoints/${delivery.endpointId}`}
          action={replayDeliveryAction}
        />
      ) : null}
      <section id="attempts" aria-labelledby="delivery-attempts" className={styles['section']}>
        <h2 id="delivery-attempts">Attempts</h2>
        {attempts === null ? (
          <PageProblemView problem={{ kind: 'invalid-cursor' }} requestId="" retryHref={path} firstPageHref={firstAttempts} headingLevel={2} />
        ) : attempts.kind === 'problem' ? (
          <PageProblemView problem={attempts.problem} requestId={attempts.requestId} retryHref={path} firstPageHref={firstAttempts} organizationName={organization.name} headingLevel={2} />
        ) : attempts.value.attempts.length === 0 ? (
          <p className={styles['note']}>No attempt yet.</p>
        ) : (
          <>
            <AttemptTimeline
              rows={attempts.value.attempts.map((attempt) => ({
                id: attempt.id,
                attemptNumber: attempt.attemptNumber,
                cycleNumber: attempt.cycleNumber,
                outcome: attempt.outcome,
                httpStatus: attempt.httpStatus,
                errorCode: attempt.errorCode,
                durationMs: attempt.durationMs,
                startedAt: attempt.startedAt,
              }))}
            />
            <KeysetPager
              label="Attempt pages"
              path={path}
              limit={attemptsPage.ok ? attemptsPage.value.limit : PAGE_SIZES.attempts}
              cursor={attemptsPage.ok ? attemptsPage.value.cursor : undefined}
              nextCursor={attempts.value.nextCursor}
              limitParam={ATTEMPTS.limitParam}
              cursorParam={ATTEMPTS.cursorParam}
              fragment="#attempts"
              filters={cyclesPage.ok ? otherList(cyclesPage.value, CYCLES) : {}}
              summary={`Showing ${attempts.value.attempts.length} ${attempts.value.attempts.length === 1 ? 'attempt' : 'attempts'}`}
            />
          </>
        )}
      </section>
      <section id="cycles" aria-labelledby="delivery-cycles" className={styles['section']}>
        <h2 id="delivery-cycles">Cycles</h2>
        {cycles === null ? (
          <PageProblemView problem={{ kind: 'invalid-cursor' }} requestId="" retryHref={path} firstPageHref={firstCycles} headingLevel={2} />
        ) : cycles.kind === 'problem' ? (
          <PageProblemView problem={cycles.problem} requestId={cycles.requestId} retryHref={path} firstPageHref={firstCycles} organizationName={organization.name} headingLevel={2} />
        ) : (
          <>
            <CycleList
              rows={cycles.value.cycles.map((cycle) => ({
                cycleNumber: cycle.cycleNumber,
                startedAt: cycle.startedAt,
                deadline: cycle.deadline,
                maxAttempts: cycle.maxAttempts,
                policyVersion: cycle.policyVersion,
                terminalStatus: cycle.terminalStatus,
              }))}
            />
            <KeysetPager
              label="Cycle pages"
              path={path}
              limit={cyclesPage.ok ? cyclesPage.value.limit : PAGE_SIZES.cycles}
              cursor={cyclesPage.ok ? cyclesPage.value.cursor : undefined}
              nextCursor={cycles.value.nextCursor}
              limitParam={CYCLES.limitParam}
              cursorParam={CYCLES.cursorParam}
              fragment="#cycles"
              filters={attemptsPage.ok ? otherList(attemptsPage.value, ATTEMPTS) : {}}
              summary={`Showing ${cycles.value.cycles.length} ${cycles.value.cycles.length === 1 ? 'cycle' : 'cycles'}`}
            />
          </>
        )}
      </section>
    </>
  );
}
