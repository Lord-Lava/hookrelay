/**
 * One clock shared by every timestamp of a page (docs/design/dashboard.md section D.13), read by
 * React through `useSyncExternalStore`: `snapshot` is the time of the last tick, so every
 * timestamp of one render uses the same instant, and `subscribe` starts a single interval for all
 * listeners. When the last listener leaves, the interval stops and the snapshot is forgotten, so
 * the next page with timestamps starts from the current time instead of the last tick of an
 * earlier page. The time source and the timers are parameters (testability rule).
 */
export interface SharedClock {
  readonly subscribe: (listener: () => void) => () => void;
  /** Milliseconds since the epoch at the last tick (or the first read since the clock was idle); never 0. */
  readonly snapshot: () => number;
}

export interface SharedClockTimers {
  readonly setInterval: (callback: () => void, milliseconds: number) => unknown;
  readonly clearInterval: (handle: unknown) => void;
}

const SYSTEM_TIMERS: SharedClockTimers = {
  setInterval: (callback, milliseconds) => setInterval(callback, milliseconds),
  clearInterval: (handle) => clearInterval(handle as ReturnType<typeof setInterval>),
};

export function createSharedClock(now: () => number, tickMs: number, timers: SharedClockTimers = SYSTEM_TIMERS): SharedClock {
  let current = 0;
  let handle: unknown;
  let running = false;
  const listeners = new Set<() => void>();

  function snapshot(): number {
    if (current === 0) {
      current = now();
    }
    return current;
  }

  function subscribe(listener: () => void): () => void {
    listeners.add(listener);
    if (!running) {
      running = true;
      handle = timers.setInterval(() => {
        current = now();
        for (const notify of listeners) {
          notify();
        }
      }, tickMs);
    }
    return () => {
      listeners.delete(listener);
      if (listeners.size === 0 && running) {
        timers.clearInterval(handle);
        running = false;
        current = 0;
      }
    };
  }

  return { subscribe, snapshot };
}
