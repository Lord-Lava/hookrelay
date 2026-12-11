'use client';

import { useEffect, useRef, useState, useSyncExternalStore } from 'react';

import { useExactTimes } from '#components/ExactTimes/ExactTimes.tsx';
import { useFixedTooltip } from '#components/Tooltip/useFixedTooltip.ts';

import { createSharedClock } from '#lib/shared-clock.ts';
import { formatLocalExact, formatRelative, formatTooltip, formatUtcExact, formatUtcExactLines } from '#lib/time.ts';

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
  /**
   * A list's time inside running text ("Revoked 2 days ago by …"; not a list cell's secondary line
   * such as "Next in 5 min"): it takes its text's width, so its column can still widen until
   * hydration. Otherwise a list's time has one width whatever its text (see the stylesheet).
   */
  readonly inline?: boolean;
}

/**
 * The server's exact UTC text of a list's time (design D.13), which stays without JavaScript, in two
 * parts that never break inside, the date and the time: two lines in a fixed-width time, and a
 * break opportunity between them in a sentence (`inline`).
 */
function ServerText({ dateTime }: { readonly dateTime: string }) {
  const [date, time] = formatUtcExactLines(dateTime);
  return (
    <>
      <span className={styles['line']}>{date}</span> <span className={styles['line']}>{time}</span>
    </>
  );
}

/**
 * A timestamp of docs/design/dashboard.md section D.13 (decisions D-UI5, Q-D3 and Q-D8). In a list
 * the time shows relative text and is not a Tab stop (Q-D8 as refined in F.9: long lists keep few
 * Tab stops): screen readers read the exact local and UTC time after it from visually hidden text,
 * pointer users see it in a tooltip on hover (kept while hovered, hidden by Escape, WCAG 1.4.13),
 * and keyboard users switch the list to exact times with its "Show exact times" button
 * (`ExactTimes`). Unless `inline`, the time has a fixed width that holds its widest relative text
 * and each line of the server's UTC text, so its column keeps its width at hydration, as the clock
 * moves and whatever its digits (main's Verify run 48651153833).
 */
export function RelativeTime({ dateTime, variant = 'list', past = true, inline = false }: RelativeTimeProps) {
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
  useFixedTooltip(tooltip, hovered);
  const utc = formatUtcExact(dateTime);
  if (variant === 'detail') {
    return <time dateTime={dateTime}>{now === 0 ? utc : formatLocalExact(dateTime)}</time>;
  }
  if (exact) {
    return <time dateTime={dateTime}>{now === 0 ? utc : formatTooltip(dateTime)}</time>;
  }
  const width = inline ? '' : (past ? styles['fixed'] : styles['fixedFuture']);
  const timeClass = `${styles['time'] ?? ''} ${width ?? ''} ${now === 0 ? (styles['server'] ?? '') : ''}`;
  return (
    <span
      className={`${styles['wrapper'] ?? ''} ${dismissed ? (styles['dismissed'] ?? '') : ''}`}
      onMouseEnter={() => setHovered(true)}
      onMouseLeave={() => {
        setHovered(false);
        setDismissed(false);
      }}
    >
      <time dateTime={dateTime} className={timeClass}>
        {now === 0 ? <ServerText dateTime={dateTime} /> : formatRelative(dateTime, now, { past })}
      </time>
      {now === 0 ? null : <span className="visuallyHidden">{` (${formatTooltip(dateTime)})`}</span>}
      <span ref={tooltip} role="tooltip" aria-hidden="true" className={styles['tooltip']}>
        {now === 0 ? utc : formatTooltip(dateTime)}
      </span>
    </span>
  );
}
