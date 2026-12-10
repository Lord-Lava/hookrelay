'use client';

import { useEffect, useId, useState, useSyncExternalStore } from 'react';

import { createSharedClock } from '#lib/shared-clock.ts';
import { formatLocalExact, formatRelative, formatTooltip, formatUtcExact } from '#lib/time.ts';

import styles from './RelativeTime.module.css';

/**
 * One shared clock for every timestamp on the page, ticking every 30 seconds. React reads it
 * through `useSyncExternalStore` with a server snapshot of 0: the server and the hydration render
 * both show the exact UTC text, then React renders again with the browser's clock and time zone,
 * so the HTML never differs during hydration. This is the approach the Next.js 16.5 documentation
 * gives for a value that changes in the browser ("useSyncExternalStore with a server snapshot",
 * docs/app/guides/preventing-flash-before-hydration.md); it needs no state set in an effect. The
 * clock forgets its time when the last timestamp unmounts (`#lib/shared-clock.ts`).
 */
const clock = createSharedClock(() => Date.now(), 30_000);

function serverNow(): number {
  return 0;
}

export interface RelativeTimeProps {
  /** An ISO-8601 instant with its zone designator, as the console API sends it. */
  readonly dateTime: string;
  /** `list` (relative text with a tooltip, focusable) or `detail` (exact local time with offset). */
  readonly variant?: 'list' | 'detail';
  /** False for deadlines such as an invitation's expiry. */
  readonly past?: boolean;
}

/** A timestamp of docs/design/dashboard.md section D.13 (decisions D-UI5, Q-D3 and Q-D8). */
export function RelativeTime({ dateTime, variant = 'list', past = true }: RelativeTimeProps) {
  const now = useSyncExternalStore(clock.subscribe, clock.snapshot, serverNow);
  const tooltipId = useId();
  const [dismissed, setDismissed] = useState(false);
  const [hovered, setHovered] = useState(false);
  useEffect(() => {
    if (!hovered) {
      return undefined;
    }
    // A tooltip shown by hover alone must be dismissible without moving the pointer (WCAG 1.4.13):
    // Escape anywhere hides it while the pointer stays.
    const onKeyDown = (event: KeyboardEvent): void => {
      if (event.key === 'Escape') {
        setDismissed(true);
      }
    };
    document.addEventListener('keydown', onKeyDown);
    return () => document.removeEventListener('keydown', onKeyDown);
  }, [hovered]);
  const utc = formatUtcExact(dateTime);
  if (variant === 'detail') {
    return <time dateTime={dateTime}>{now === 0 ? utc : formatLocalExact(dateTime)}</time>;
  }
  return (
    <span
      className={`${styles['wrapper'] ?? ''} ${dismissed ? (styles['dismissed'] ?? '') : ''}`}
      onMouseEnter={() => setHovered(true)}
      onMouseLeave={() => {
        setHovered(false);
        setDismissed(false);
      }}
    >
      <time
        dateTime={dateTime}
        className={styles['time']}
        tabIndex={0}
        aria-describedby={tooltipId}
        onKeyDown={(event) => {
          if (event.key === 'Escape') {
            setDismissed(true);
          }
        }}
        onBlur={() => setDismissed(false)}
      >
        {now === 0 ? utc : formatRelative(dateTime, now, { past })}
      </time>
      <span role="tooltip" id={tooltipId} className={styles['tooltip']}>
        {now === 0 ? utc : formatTooltip(dateTime)}
      </span>
    </span>
  );
}
