import { Lock, SearchX, TriangleExclamationPoint } from 'lucide-react';
import type { LucideIcon } from 'lucide-react';
import Link from '#components/Link/Link.tsx';
import type { ReactNode } from 'react';

import { button } from '#components/Button/Button.tsx';

import styles from './ProblemView.module.css';

function Problem({ icon: Icon, title, children }: { readonly icon: LucideIcon; readonly title: string; readonly children: ReactNode }) {
  return (
    <section className={styles['problem']}>
      <Icon className={styles['icon']} />
      <h1>{title}</h1>
      {children}
    </section>
  );
}

/** 404, also for another organization's ID: "not found" without a hint (section D.19). */
export function NotFoundView() {
  return (
    <Problem icon={SearchX} title="Page not found">
      <p>This page does not exist, or you do not have access to it.</p>
      <Link href="/organizations" className={button.primary}>
        Go to your organizations
      </Link>
    </Problem>
  );
}

export interface ForbiddenViewProps {
  /** Named only when the path made it known. */
  readonly organizationName?: string | undefined;
  readonly back?: { readonly href: string; readonly label: string } | undefined;
}

/** 403: the role does not allow the page (section D.19); the organization is named only when known. */
export function ForbiddenView({ organizationName, back }: ForbiddenViewProps) {
  return (
    <Problem icon={Lock} title="You do not have permission">
      <p>
        {organizationName === undefined
          ? 'Your role does not allow this. Ask an owner or admin of the organization.'
          : `Your role in ${organizationName} does not allow this. Ask an owner or admin of the organization.`}
      </p>
      {back === undefined ? null : <Link href={back.href}>Go back to {back.label}</Link>}
    </Problem>
  );
}

/** An unexpected error: the request ID only, never exception text (section D.19). */
export function UnexpectedErrorView({ requestId, retryHref }: { readonly requestId: string; readonly retryHref: string }) {
  return (
    <Problem icon={TriangleExclamationPoint} title="Something went wrong">
      <p>Try again. If it keeps happening, contact support with this request ID.</p>
      <p>
        Request ID: <span className={styles['requestId']}>{requestId}</span>
      </p>
      <div className={styles['actions']}>
        <a href={retryHref} className={button.primary}>
          Try again
        </a>
        <Link href="/organizations">Go to your organizations</Link>
      </div>
    </Problem>
  );
}

/** 429 or 503 with the wait from `Retry-After` (section D.19). */
export function WaitView({
  kind,
  retryAfterSeconds,
  retryHref,
}: {
  readonly kind: 'rate-limited' | 'unavailable';
  readonly retryAfterSeconds: number | undefined;
  readonly retryHref: string;
}) {
  const wait = retryAfterSeconds ?? (kind === 'rate-limited' ? 60 : 5);
  return (
    <Problem icon={TriangleExclamationPoint} title={kind === 'rate-limited' ? 'Too many requests' : 'HookRelay is temporarily unavailable'}>
      <p>Try again in {wait} seconds.</p>
      <a href={retryHref} className={button.primary}>
        Try again
      </a>
    </Problem>
  );
}

/** The page decisions of the DAL (`PageProblem` of src/server/dal/render.ts), as plain data. */
export type PageProblemData =
  | { readonly kind: 'not-found' | 'verify-email' | 'forbidden' | 'invalid-cursor' | 'error' }
  | { readonly kind: 'rate-limited' | 'unavailable'; readonly retryAfterSeconds: number | undefined };

export interface PageProblemViewProps {
  readonly problem: PageProblemData;
  readonly requestId: string;
  /** The same page again ("Try again"). */
  readonly retryHref: string;
  /** The list's first page, for an invalid cursor. */
  readonly firstPageHref?: string;
  readonly organizationName?: string | undefined;
  readonly back?: { readonly href: string; readonly label: string } | undefined;
}

/** A console problem of a page load as the page's content (design sections D.19 and F.5). */
export function PageProblemView({ problem, requestId, retryHref, firstPageHref, organizationName, back }: PageProblemViewProps) {
  switch (problem.kind) {
    case 'not-found':
    case 'verify-email':
      return <NotFoundView />;
    case 'forbidden':
      return <ForbiddenView organizationName={organizationName} back={back} />;
    case 'invalid-cursor':
      return (
        <Problem icon={SearchX} title="This page link is no longer valid">
          <Link href={firstPageHref ?? retryHref} className={button.primary}>
            First page
          </Link>
        </Problem>
      );
    case 'rate-limited':
    case 'unavailable':
      return <WaitView kind={problem.kind} retryAfterSeconds={problem.retryAfterSeconds} retryHref={retryHref} />;
    case 'error':
      return <UnexpectedErrorView requestId={requestId} retryHref={retryHref} />;
  }
}
