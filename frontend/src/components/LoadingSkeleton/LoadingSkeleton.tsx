'use client';

import { useEffect } from 'react';

import { PageHeader } from '#components/PageHeader/PageHeader.tsx';

import styles from './LoadingSkeleton.module.css';

const ROWS = [0, 1, 2, 3, 4] as const;

export interface LoadingSkeletonProps {
  /** The page's title when it is known before its data (a fixed title such as "Members"), as its h1. */
  readonly title?: string;
}

/**
 * The loading state of docs/design/dashboard.md section D.18: the `PageHeader` text that is
 * already known (`title`, the page's h1; a block when the title comes from the page's data), static
 * skeleton blocks (`surface-sunken`, `radius-sm`, no shimmer) for the breadcrumb and five rows, a
 * visually hidden "Loading…" status, and `aria-busy="true"` on the shell's `<main>` while it is
 * shown (set from the browser, because `<main>` belongs to the layout; without JavaScript the
 * status text remains). Its root carries `data-loading-skeleton`, in the server's HTML too: while
 * it is in `<main>`, a Tab from `<main>` waits for the page (`PendingContentFocus`, design D.1).
 */
export function LoadingSkeleton({ title }: LoadingSkeletonProps = {}) {
  useEffect(() => {
    const main = document.getElementById('main');
    main?.setAttribute('aria-busy', 'true');
    return () => main?.removeAttribute('aria-busy');
  }, []);
  return (
    <div className={styles['skeleton']} data-loading-skeleton="">
      <p role="status" className="visuallyHidden">
        Loading…
      </p>
      <div aria-hidden="true" className={`${styles['block'] ?? ''} ${styles['crumbs'] ?? ''}`} />
      {title === undefined ? <div aria-hidden="true" className={`${styles['block'] ?? ''} ${styles['title'] ?? ''}`} /> : <PageHeader title={title} />}
      <div aria-hidden="true" className={styles['blocks']}>
        {ROWS.map((row) => (
          <div key={row} className={`${styles['block'] ?? ''} ${styles['row'] ?? ''}`} />
        ))}
      </div>
    </div>
  );
}
