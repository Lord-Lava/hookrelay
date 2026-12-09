/** Runs a state update and commits it to the DOM before returning (React's `flushSync`). */
export type SyncCommit = (update: () => void) => void;

/**
 * Discards a one-time value when the page is left (docs/design/dashboard.md D.12): on `pagehide`
 * the update is committed synchronously, because a browser freezes the page into its back-forward
 * cache right after the event, and a queued React update would leave the value in the frozen DOM;
 * on `pageshow` from that cache (`persisted`), the value is discarded again in case a browser froze
 * the page before the commit. Returns the function that removes both listeners.
 */
export function discardOnLeave(target: EventTarget, discard: () => void, commit: SyncCommit): () => void {
  const onPageHide = (): void => commit(discard);
  const onPageShow = (event: Event): void => {
    if ('persisted' in event && event.persisted === true) {
      commit(discard);
    }
  };
  target.addEventListener('pagehide', onPageHide);
  target.addEventListener('pageshow', onPageShow);
  return () => {
    target.removeEventListener('pagehide', onPageHide);
    target.removeEventListener('pageshow', onPageShow);
  };
}
