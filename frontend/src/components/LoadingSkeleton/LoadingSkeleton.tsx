'use client';

import { useEffect } from 'react';

import styles from './LoadingSkeleton.module.css';

const ROWS = [0, 1, 2, 3, 4] as const;

/**
 * The loading state of docs/design/dashboard.md section D.18: static skeleton blocks
 * (`surface-sunken`, `radius-sm`, no shimmer) for the page header and five rows, a visually hidden
 * "Loading…" status, and `aria-busy="true"` on the shell's `<main>` while it is shown (set from the
 * browser, because `<main>` belongs to the layout; without JavaScript the status text remains).
 */
export function LoadingSkeleton() {
  useEffect(() => {
    const main = document.getElementById('main');
    main?.setAttribute('aria-busy', 'true');
    return () => main?.removeAttribute('aria-busy');
  }, []);
  return (
    <div className={styles['skeleton']}>
      <p role="status" className="visuallyHidden">
        Loading…
      </p>
      <div aria-hidden="true" className={styles['blocks']}>
        <div className={`${styles['block'] ?? ''} ${styles['crumbs'] ?? ''}`} />
        <div className={`${styles['block'] ?? ''} ${styles['title'] ?? ''}`} />
        {ROWS.map((row) => (
          <div key={row} className={`${styles['block'] ?? ''} ${styles['row'] ?? ''}`} />
        ))}
      </div>
    </div>
  );
}
