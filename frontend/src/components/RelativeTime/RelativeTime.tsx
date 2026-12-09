'use client';

import { useId, useState, useSyncExternalStore } from 'react';

import { formatLocalExact, formatRelative, formatTooltip, formatUtcExact } from '#lib/time.ts';

import styles from './RelativeTime.module.css';

/**
 * One shared clock for every timestamp on the page, ticking every 30 seconds. React reads it
 * through `useSyncExternalStore` with a server snapshot of 0: the server and the hydration render
 * both show the exact UTC text, then React renders again with the browser's clock and time zone,
 * so the HTML never differs during hydration. This is the approach the Next.js 16.5 documentation
 * gives for a value that changes in the browser ("useSyncExternalStore with a server snapshot",
 * docs/app/guides/preventing-flash-before-hydration.md); it needs no state set in an effect.
 */
const TICK_MS = 30_000;
let current = 0;
let timer: ReturnType<typeof setInterval> | undefined;
const listeners = new Set<() => void>();

function subscribe(listener: () => void): () => void {
  listeners.add(listener);
  if (timer === undefined) {
    timer = setInterval(() => {
      current = Date.now();
      for (const notify of listeners) {
        notify();
      }
    }, TICK_MS);
  }
  return () => {
    listeners.delete(listener);
    if (listeners.size === 0 && timer !== undefined) {
      clearInterval(timer);
      timer = undefined;
    }
  };
}

function clientNow(): number {
  if (current === 0) {
    current = Date.now();
  }
  return current;
}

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
  const now = useSyncExternalStore(subscribe, clientNow, serverNow);
  const tooltipId = useId();
  const [dismissed, setDismissed] = useState(false);
  const utc = formatUtcExact(dateTime);
  if (variant === 'detail') {
    return <time dateTime={dateTime}>{now === 0 ? utc : formatLocalExact(dateTime)}</time>;
  }
  return (
    <span
      className={`${styles['wrapper'] ?? ''} ${dismissed ? (styles['dismissed'] ?? '') : ''}`}
      onMouseLeave={() => setDismissed(false)}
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
