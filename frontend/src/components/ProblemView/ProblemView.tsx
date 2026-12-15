import { Lock, SearchX, TriangleExclamationPoint } from 'lucide-react';
import type { LucideIcon } from 'lucide-react';
import Link from '#components/Link/Link.tsx';
import type { ReactNode } from 'react';

import { button } from '#components/Button/Button.tsx';
import { tryAgainIn } from '#lib/format.ts';
import { brand } from '#lib/brand.ts';

import styles from './ProblemView.module.css';

/**
 * The title's heading level: 1 when the problem is the page (the default), 2 when it sits under
 * the page's own `PageHeader` h1, so a page never has two h1 elements.
 */
export type ProblemHeadingLevel = 1 | 2;

function Problem({
  icon: Icon,
  title,
  headingLevel = 1,
  children,
}: {
  readonly icon: LucideIcon;
  readonly title: string;
  readonly headingLevel?: ProblemHeadingLevel | undefined;
  readonly children: ReactNode;
}) {
  const Heading = headingLevel === 2 ? 'h2' : 'h1';
  return (
    <section className={styles['problem']}>
      <Icon className={styles['icon']} />
      <Heading>{title}</Heading>
      {children}
    </section>
  );
}

/** 404, also for another organization's ID: "not found" without a hint (section D.19). */
export function NotFoundView({ headingLevel }: { readonly headingLevel?: ProblemHeadingLevel | undefined } = {}) {
  return (
    <Problem icon={SearchX} title="Page not found" headingLevel={headingLevel}>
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
  readonly headingLevel?: ProblemHeadingLevel | undefined;
}

/** 403: the role does not allow the page (section D.19); the organization is named only when known. */
export function ForbiddenView({ organizationName, back, headingLevel }: ForbiddenViewProps) {
  return (
    <Problem icon={Lock} title="You do not have permission" headingLevel={headingLevel}>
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
export function UnexpectedErrorView({
  requestId,
  retryHref,
  headingLevel,
}: {
  readonly requestId: string;
  readonly retryHref: string;
  readonly headingLevel?: ProblemHeadingLevel | undefined;
}) {
  return (
    <Problem icon={TriangleExclamationPoint} title="Something went wrong" headingLevel={headingLevel}>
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
  headingLevel,
}: {
  readonly kind: 'rate-limited' | 'unavailable';
  readonly retryAfterSeconds: number | undefined;
  readonly retryHref: string;
  readonly headingLevel?: ProblemHeadingLevel | undefined;
}) {
  const wait = retryAfterSeconds ?? (kind === 'rate-limited' ? 60 : 5);
  return (
    <Problem
      icon={TriangleExclamationPoint}
      title={kind === 'rate-limited' ? 'Too many requests' : `${brand.productName} is temporarily unavailable`}
      headingLevel={headingLevel}
    >
      <p>{tryAgainIn(wait)}</p>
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
  /** 2 when the page's `PageHeader` already renders the h1. */
  readonly headingLevel?: ProblemHeadingLevel | undefined;
}

/** A console problem of a page load as the page's content (design sections D.19 and F.5). */
export function PageProblemView({ problem, requestId, retryHref, firstPageHref, organizationName, back, headingLevel }: PageProblemViewProps) {
  switch (problem.kind) {
    case 'not-found':
    case 'verify-email':
      return <NotFoundView headingLevel={headingLevel} />;
    case 'forbidden':
      return <ForbiddenView organizationName={organizationName} back={back} headingLevel={headingLevel} />;
    case 'invalid-cursor':
      return (
        <Problem icon={SearchX} title="This page link is no longer valid" headingLevel={headingLevel}>
          <Link href={firstPageHref ?? retryHref} className={button.primary}>
            First page
          </Link>
        </Problem>
      );
    case 'rate-limited':
    case 'unavailable':
      return <WaitView kind={problem.kind} retryAfterSeconds={problem.retryAfterSeconds} retryHref={retryHref} headingLevel={headingLevel} />;
    case 'error':
      return <UnexpectedErrorView requestId={requestId} retryHref={retryHref} headingLevel={headingLevel} />;
  }
}
