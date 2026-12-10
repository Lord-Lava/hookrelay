'use client';

import { createContext, useCallback, useContext, useEffect, useMemo, useRef, useState } from 'react';
import type { ReactNode } from 'react';

import { Banner } from '#components/Banner/Banner.tsx';

import styles from './PageStatus.module.css';

interface PageStatusValue {
  readonly message: string | null;
  /** Set until the region has taken focus for the latest message. */
  readonly focusPending: boolean;
  readonly announce: (message: string) => void;
  /** Removes the message: the next action has started (D.17: a result lasts until then). */
  readonly clear: () => void;
  readonly focused: () => void;
}

const PageStatusContext = createContext<PageStatusValue | null>(null);

/**
 * The page's status message of docs/design/dashboard.md D.10 and D.17, kept above the list it
 * concerns: a row action reports its result here, and focus moves here when the row (and its
 * trigger) no longer exists. The message survives the list's re-render after the change, including
 * the switch from a table to the empty state.
 */
export function PageStatusProvider({ children }: { readonly children: ReactNode }) {
  const [message, setMessage] = useState<string | null>(null);
  const [focusPending, setFocusPending] = useState(false);
  const announce = useCallback((next: string) => {
    setMessage(next);
    setFocusPending(true);
  }, []);
  const clear = useCallback(() => {
    setMessage(null);
    setFocusPending(false);
  }, []);
  const focused = useCallback(() => setFocusPending(false), []);
  const value = useMemo(() => ({ message, focusPending, announce, clear, focused }), [message, focusPending, announce, clear, focused]);
  return <PageStatusContext value={value}>{children}</PageStatusContext>;
}

/** Reports a result in the page's status region (a no-op outside a {@link PageStatusProvider}). */
export function useAnnounce(): (message: string) => void {
  return useContext(PageStatusContext)?.announce ?? noop;
}

/** Removes the page's status message when the next action starts (a no-op outside a provider). */
export function useClearPageStatus(): () => void {
  return useContext(PageStatusContext)?.clear ?? noop;
}

function noop(): void {
  // Outside a provider there is no region to report to.
}

/** The `role="status"` region; it takes focus for a new message (D.10: the trigger is gone). */
export function PageStatusRegion() {
  const status = useContext(PageStatusContext);
  const ref = useRef<HTMLDivElement>(null);
  const message = status?.message ?? null;
  const focusPending = status?.focusPending ?? false;
  const focused = status?.focused;
  useEffect(() => {
    if (!focusPending || message === null) {
      return undefined;
    }
    // After the frame, so a dialog that closes in the same commit has returned focus to its
    // trigger first (or lost it with a row that is gone); the message then takes it.
    const frame = requestAnimationFrame(() => {
      ref.current?.focus();
      focused?.();
    });
    return () => cancelAnimationFrame(frame);
  }, [focusPending, message, focused]);
  return (
    <div ref={ref} tabIndex={-1} role="status" className={styles['status']}>
      {message === null ? null : (
        <Banner tone="success">
          <p>{message}</p>
        </Banner>
      )}
    </div>
  );
}
