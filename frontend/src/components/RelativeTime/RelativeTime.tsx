'use client';

import { useEffect, useLayoutEffect, useRef, useState, useSyncExternalStore } from 'react';

import { useExactTimes } from '#components/ExactTimes/ExactTimes.tsx';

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
  /** `list` (relative text with the exact time for screen readers and on hover) or `detail` (exact local time with offset). */
  readonly variant?: 'list' | 'detail';
  /** False for deadlines such as an invitation's expiry. */
  readonly past?: boolean;
}

/** The tooltip's distance from the viewport's edges and from the time, in CSS px. */
const EDGE_PX = 8;
const GAP_PX = 4;

/**
 * Places a shown tooltip above its time with fixed coordinates, kept inside the viewport (a table
 * region that scrolls sideways would otherwise cut it off; F.9 accessibility review A7). Set
 * through the CSSOM, which the style-src policy does not govern (design H.2).
 */
function placeTooltip(tooltip: HTMLElement): void {
  const anchor = tooltip.parentElement?.getBoundingClientRect();
  if (anchor === undefined) {
    return;
  }
  const box = tooltip.getBoundingClientRect();
  const left = Math.min(Math.max(anchor.left, EDGE_PX), Math.max(EDGE_PX, window.innerWidth - EDGE_PX - box.width));
  const top = Math.max(EDGE_PX, anchor.top - GAP_PX - box.height);
  tooltip.style.setProperty('left', `${Math.round(left)}px`);
  tooltip.style.setProperty('top', `${Math.round(top)}px`);
}

/**
 * A timestamp of docs/design/dashboard.md section D.13 (decisions D-UI5, Q-D3 and Q-D8). In a list
 * the time shows relative text and is not a Tab stop (Q-D8 as refined in F.9: long lists keep few
 * Tab stops): screen readers read the exact local and UTC time after it from visually hidden text,
 * pointer users see it in a tooltip on hover (kept while hovered, hidden by Escape, WCAG 1.4.13),
 * and keyboard users switch the list to exact times with its "Show exact times" button
 * (`ExactTimes`).
 */
export function RelativeTime({ dateTime, variant = 'list', past = true }: RelativeTimeProps) {
  const now = useSyncExternalStore(clock.subscribe, clock.snapshot, serverNow);
  const exact = useExactTimes();
  const tooltip = useRef<HTMLSpanElement>(null);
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
  useLayoutEffect(() => {
    const element = tooltip.current;
    if (!hovered || element === null) {
      return undefined;
    }
    const place = (): void => placeTooltip(element);
    place();
    // Shown only once placed: before this effect the hover rule displays it at the viewport's corner.
    element.dataset['placed'] = '';
    window.addEventListener('scroll', place, true);
    window.addEventListener('resize', place);
    return () => {
      delete element.dataset['placed'];
      window.removeEventListener('scroll', place, true);
      window.removeEventListener('resize', place);
    };
  }, [hovered]);
  const utc = formatUtcExact(dateTime);
  if (variant === 'detail') {
    return <time dateTime={dateTime}>{now === 0 ? utc : formatLocalExact(dateTime)}</time>;
  }
  if (exact) {
    return <time dateTime={dateTime}>{now === 0 ? utc : formatTooltip(dateTime)}</time>;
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
      <time dateTime={dateTime} className={styles['time']}>
        {now === 0 ? utc : formatRelative(dateTime, now, { past })}
      </time>
      {now === 0 ? null : <span className="visuallyHidden">{` (${formatTooltip(dateTime)})`}</span>}
      <span ref={tooltip} role="tooltip" aria-hidden="true" className={styles['tooltip']}>
        {now === 0 ? utc : formatTooltip(dateTime)}
      </span>
    </span>
  );
}
