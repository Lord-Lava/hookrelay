/**
 * The timing of the idle warning (docs/FRONTEND_PLAN.md F.9 H; docs/design/dashboard.md D.20): a
 * browser-side countdown to the session's end that never trusts a clock it cannot trust.
 *
 * - **Durations, not instants.** The server answers how many milliseconds remain until the earlier
 *   of the idle and absolute deadlines (`getIdleDeadline()`, `extendSession()`). The countdown runs
 *   on the monotonic clock (`performance.now()`) from the instant the request was sent, so the
 *   request's whole round trip is subtracted (the conservative estimate). `Date.now()` is never
 *   compared with anything the server sent, so a browser clock hours off changes nothing.
 * - **Recheck before acting.** Two minutes before the estimated end the monitor asks the server
 *   again: activity in this tab or another (a soft navigation, a form) moves the server's deadline,
 *   so a server answer inside the warning window opens the dialog (a failed warning-time read is
 *   tried once more after 7.5 seconds, and only if that fails too does the last answer's estimate
 *   open it, so a lost connection cannot hide the warning), and only a server answer of "ended"
 *   signs the browser out. A local countdown that reaches zero asks the server again too; a failed
 *   request shows "try again" and never counts as the session's end; the server is then asked again
 *   on its own, backing off from 30 seconds to 100 (the warning window less 20 seconds, so a
 *   returning connection still finds 20 seconds to act, WCAG 2.2.1), also after the user closed
 *   that dialog, and at once when the browser reports it is `online` again. A failed read after a
 *   wake is tried once more after 3 seconds before that dialog shows.
 * - **Resume.** Browsers on macOS and Linux do not advance `performance.now()` while the device
 *   sleeps, and waking a visible tab may fire neither `visibilitychange` nor a persisted `pageshow`.
 *   So besides those two events a watchdog compares the browser's own wall clock with its monotonic
 *   clock every 15 seconds (never with a server time). On any of the three the monitor cancels its
 *   countdown, hides the dialog, discards every answer of a request started before, and asks the
 *   server before anything else.
 * - **Absolute expiry.** `extendSession()` cannot move it (the server's `touch` rewrites only the
 *   last activity), so after "Stay signed in" an answer inside the window keeps the dialog open with
 *   the absolute copy; a dialog the user closed at the absolute limit stays closed.
 *
 * Pure: the clocks, the timers and the two Server Actions are parameters (testability rule of
 * FRONTEND_PLAN section 5.2); `IdleWarning` is the React binding.
 */

/** The warning opens this long before the session ends (design D.20: "in 2 minutes"). */
export const WARNING_WINDOW_MS = 120_000;
/** The wall-clock watchdog's period (FRONTEND_PLAN F.9 H, PROPOSED). */
export const WATCHDOG_INTERVAL_MS = 15_000;
/** How far the wall clock may run ahead of the monotonic clock in one period before it counts as a wake. */
export const DRIFT_THRESHOLD_MS = 5_000;
/** The shortest wait before a recheck, so an answer at or past the local estimate cannot loop at once. */
export const MINIMUM_RECHECK_MS = 1_000;
/**
 * After a check that could not reach the server, the server is asked again on its own after this
 * long, then after twice as long each time up to {@link RETRY_MAX_MS}, also when the user closed
 * the "could not check" dialog, so the session cannot end without a warning once the connection
 * is back (WCAG 2.2.1; F.9 accessibility review A1).
 */
export const RETRY_INITIAL_MS = 30_000;
/**
 * The least time a warning must leave the user (WCAG 2.2.1 asks for at least 20 seconds to act).
 * The automatic retries back off to at most the warning window less this, so a retry that finds
 * the connection back still opens the warning with at least this long left.
 */
export const MINIMUM_WARNING_MS = 20_000;
/** The longest wait between automatic retries (F.9 PR review 4). */
export const RETRY_MAX_MS = WARNING_WINDOW_MS - MINIMUM_WARNING_MS;
/**
 * A failed warning-time read is tried once more after this long, silently, before the local
 * estimate opens the warning: soft navigations move the server's deadline without the countdown
 * knowing, so the estimate alone could warn an active user (F.9 PR review 3).
 */
export const WARNING_RETRY_MS = 7_500;
/** A failed read after a wake is tried once more after this long before "could not check" shows (Wi-Fi often returns a moment after the wake). */
export const RESUME_RETRY_MS = 3_000;

export type SessionLimit = 'idle' | 'absolute';

/**
 * What `getIdleDeadline()` and `extendSession()` answer: the server's own remaining duration and the
 * limit that ends the session first, or `ended` when the session is absent or expired.
 */
export type IdleDeadline =
  | { readonly session: 'live'; readonly remainingMs: number; readonly limit: SessionLimit }
  | { readonly session: 'ended' };

/** What `IdleWarning` shows. */
export type IdleView =
  | { readonly kind: 'hidden' }
  | {
      readonly kind: 'warning';
      readonly limit: SessionLimit;
      /** Whole minutes until the end, rounded up, at least 1; set when the dialog opens, not updated live. */
      readonly minutes: number;
      /** "Stay signed in" is running. */
      readonly pending: boolean;
      /** The last "Stay signed in" failed (network or server error); the session was not extended. */
      readonly failed: boolean;
    }
  /** The server could not be asked; the session is not treated as ended ("Try again"). */
  | { readonly kind: 'unconfirmed'; readonly pending: boolean };

export const HIDDEN: IdleView = { kind: 'hidden' };

export interface IdleTimers {
  readonly setTimeout: (callback: () => void, milliseconds: number) => unknown;
  readonly clearTimeout: (handle: unknown) => void;
  readonly setInterval: (callback: () => void, milliseconds: number) => unknown;
  readonly clearInterval: (handle: unknown) => void;
}

export interface IdleMonitorOptions {
  /** `performance.now()`: the countdown's only clock. */
  readonly monotonicNow: () => number;
  /** `Date.now()`: read by the watchdog only, and only against its own previous reading. */
  readonly wallNow: () => number;
  /** Whether the document is visible; a hidden tab's throttled timers are not a wake (its return is). */
  readonly isVisible: () => boolean;
  readonly timers: IdleTimers;
  /** The read-only `getIdleDeadline()` Server Action. */
  readonly readDeadline: () => Promise<IdleDeadline>;
  /** The `extendSession()` Server Action ("Stay signed in"). */
  readonly extend: () => Promise<IdleDeadline>;
  readonly render: (view: IdleView) => void;
  /** The server confirmed the end: go to `/auth/session-ended`. */
  readonly sessionEnded: () => void;
  /** A check's answer (or failure) has been handled: IdleWarning marks its first one in the DOM. */
  readonly checked?: () => void;
}

/** Why a check runs; a failed check falls back to the local estimate only for `hydration`, `warning`, `warning-retry` and `online`. */
type CheckReason = 'hydration' | 'warning' | 'warning-retry' | 'zero' | 'resume' | 'resume-retry' | 'retry' | 'automatic' | 'online';

/** `minutes` of a warning `remainingMs` before the end. */
export function warningMinutes(remainingMs: number): number {
  return Math.max(1, Math.ceil(remainingMs / 60_000));
}

/** The dialog's "N minutes", singular for one. */
export function minutesText(minutes: number): string {
  return minutes === 1 ? '1 minute' : `${minutes} minutes`;
}

/**
 * What Escape (the dialog's `cancel` event) does: "Stay signed in" at the idle limit, since closing
 * the warning means carrying on; "Close" at the absolute limit; and closing the could-not-check
 * dialog, whose automatic retries go on.
 */
export function escapeAction(view: IdleView): 'extend' | 'dismiss-absolute' | 'dismiss-unconfirmed' | 'none' {
  if (view.kind === 'warning') {
    return view.limit === 'idle' ? 'extend' : 'dismiss-absolute';
  }
  return view.kind === 'unconfirmed' ? 'dismiss-unconfirmed' : 'none';
}

/** Where the browser's two clocks come from: `globalThis` in the browser, a stub in tests. */
export interface ClockSource {
  readonly performance: { now(): number };
  readonly Date: { now(): number };
}

/**
 * The browser's clocks for {@link IdleMonitor}: the countdown on `performance.now()`, the watchdog's
 * wall clock on `Date.now()`. Exported so a test pins the countdown to the monotonic clock.
 */
export function browserClocks(source: ClockSource = globalThis): Pick<IdleMonitorOptions, 'monotonicNow' | 'wallNow'> {
  return {
    monotonicNow: () => source.performance.now(),
    wallNow: () => source.Date.now(),
  };
}

/** The loop breaker's URL for the page being left (FRONTEND_PLAN F.2 H.9; the route validates `returnTo`). */
export function sessionEndedUrl(pathAndQuery: string): string {
  return `/auth/session-ended?${new URLSearchParams({ returnTo: pathAndQuery }).toString()}`;
}

export class IdleMonitor {
  readonly #options: IdleMonitorOptions;
  /** Bumped by every check, extension, resume and stop: an answer of an older epoch is discarded. */
  #epoch = 0;
  #countdown: unknown = undefined;
  #watchdog: unknown = undefined;
  #lastWall = 0;
  #lastMonotonic = 0;
  /** The monotonic instant the session ends at by the last answer; null when unknown (after a resume). */
  #endsAt: number | null = null;
  #limit: SessionLimit = 'idle';
  #view: IdleView = HIDDEN;
  /** The user closed the warning at the absolute limit, which nothing can move. */
  #absoluteDismissed = false;
  /** The user closed the could-not-check dialog: automatic retries stay silent until one succeeds. */
  #unconfirmedDismissed = false;
  /** The wait before the next automatic retry after a failed check. */
  #retryDelay = RETRY_INITIAL_MS;
  /** The last check failed and no answer has arrived since: the browser's `online` event asks again. */
  #failing = false;
  #stopped = false;

  constructor(options: IdleMonitorOptions) {
    this.#options = options;
  }

  /**
   * Starts the countdown from the layout's server-calculated value (`initial`; its transit is
   * unknown, so the first check follows at once), the watchdog, and that first check.
   */
  start(initial: IdleDeadline | null): void {
    const now = this.#options.monotonicNow();
    if (initial?.session === 'live') {
      this.#endsAt = now + initial.remainingMs;
      this.#limit = initial.limit;
      this.#schedule();
    }
    this.#resetWatchdog();
    this.#watchdog = this.#options.timers.setInterval(() => this.#tick(), WATCHDOG_INTERVAL_MS);
    void this.#check('hydration');
  }

  stop(): void {
    this.#stopped = true;
    this.#epoch += 1;
    this.#clearCountdown();
    if (this.#watchdog !== undefined) {
      this.#options.timers.clearInterval(this.#watchdog);
      this.#watchdog = undefined;
    }
  }

  /**
   * A possible wake: `visibilitychange` to visible, a persisted `pageshow`, or the watchdog. The
   * monotonic estimate may be wrong by however long the device slept, so it is dropped with the
   * countdown and the dialog, and the server is asked before anything resumes.
   */
  resume(): void {
    if (this.#stopped) {
      return;
    }
    this.#epoch += 1;
    this.#clearCountdown();
    this.#endsAt = null;
    this.#unconfirmedDismissed = false;
    this.#resetWatchdog();
    this.#show(HIDDEN);
    void this.#check('resume');
  }

  /** "Stay signed in": touches the session; the absolute limit never moves. */
  async extend(): Promise<void> {
    const view = this.#view;
    if (this.#stopped || view.kind !== 'warning' || view.pending) {
      return;
    }
    const epoch = ++this.#epoch;
    this.#show({ ...view, pending: true, failed: false });
    const started = this.#options.monotonicNow();
    let answer: IdleDeadline;
    try {
      answer = await this.#options.extend();
    } catch {
      if (epoch === this.#epoch && !this.#stopped) {
        this.#show({ ...view, pending: false, failed: true });
        this.#schedule();
      }
      return;
    }
    if (epoch === this.#epoch && !this.#stopped) {
      this.#apply(answer, started);
    }
  }

  /** "Close" of the warning at the absolute limit: it stays closed; at zero the server is asked. */
  dismissAbsolute(): void {
    if (this.#view.kind === 'warning' && this.#view.limit === 'absolute') {
      this.#absoluteDismissed = true;
      this.#show(HIDDEN);
    }
  }

  /** "Try again" after a failed check. */
  retry(): void {
    if (this.#stopped || this.#view.kind !== 'unconfirmed' || this.#view.pending) {
      return;
    }
    this.#clearCountdown();
    this.#show({ kind: 'unconfirmed', pending: true });
    void this.#check('retry');
  }

  /**
   * The browser's `online` event: after a failed check, the server is asked at once and the
   * backoff starts over (F.9 PR review 4). Without a failed check, or while "Stay signed in" runs,
   * nothing happens.
   */
  online(): void {
    const view = this.#view;
    if (this.#stopped || !this.#failing || (view.kind === 'warning' && view.pending)) {
      return;
    }
    this.#clearCountdown();
    this.#retryDelay = RETRY_INITIAL_MS;
    void this.#check('online');
  }

  /**
   * Escape on the unconfirmed dialog: closed, while the automatic retries go on; a retry that
   * reaches the server shows the warning again if the window has begun.
   */
  dismissUnconfirmed(): void {
    if (this.#view.kind === 'unconfirmed') {
      this.#unconfirmedDismissed = true;
      this.#show(HIDDEN);
    }
  }

  async #check(reason: CheckReason): Promise<void> {
    const epoch = ++this.#epoch;
    const started = this.#options.monotonicNow();
    let answer: IdleDeadline;
    try {
      answer = await this.#options.readDeadline();
    } catch {
      if (epoch === this.#epoch && !this.#stopped) {
        this.#failed(reason);
      }
      this.#options.checked?.();
      return;
    }
    if (epoch === this.#epoch && !this.#stopped) {
      this.#apply(answer, started);
    }
    this.#options.checked?.();
  }

  /** A server answer to a request sent at the monotonic instant `started`. */
  #apply(answer: IdleDeadline, started: number): void {
    if (answer.session === 'ended') {
      this.#end();
      return;
    }
    if (answer.limit === 'idle') {
      this.#absoluteDismissed = false;
    }
    this.#unconfirmedDismissed = false;
    this.#retryDelay = RETRY_INITIAL_MS;
    this.#failing = false;
    this.#endsAt = started + answer.remainingMs;
    this.#limit = answer.limit;
    this.#follow();
  }

  /** Shows or hides the dialog for the current estimate and schedules the next check. */
  #follow(): void {
    const left = (this.#endsAt ?? 0) - this.#options.monotonicNow();
    if (left > WARNING_WINDOW_MS) {
      // Outside the window: re-arm (the dialog closes if it was open).
      this.#show(HIDDEN);
    } else if (this.#limit === 'absolute' && this.#absoluteDismissed) {
      this.#show(HIDDEN);
    } else {
      const view = this.#view;
      const minutes = view.kind === 'warning' && view.limit === this.#limit ? view.minutes : warningMinutes(left);
      this.#show({ kind: 'warning', limit: this.#limit, minutes, pending: false, failed: false });
    }
    this.#schedule();
  }

  /**
   * A check that could not reach the server. A warning-time read is tried once more, silently,
   * while that leaves the user enough time; a read after a wake once more after a moment. Then the
   * local estimate of an earlier answer (or the layout's) opens the warning if it still stands,
   * and otherwise "could not check" shows and the automatic retries begin.
   */
  #failed(reason: CheckReason): void {
    this.#failing = true;
    const left = this.#endsAt === null ? 0 : this.#endsAt - this.#options.monotonicNow();
    if (reason === 'warning' && left - WARNING_RETRY_MS > MINIMUM_WARNING_MS) {
      this.#retryOnce('warning-retry', WARNING_RETRY_MS);
      return;
    }
    if (reason === 'resume') {
      this.#retryOnce('resume-retry', RESUME_RETRY_MS);
      return;
    }
    if ((reason === 'hydration' || reason === 'warning' || reason === 'warning-retry' || reason === 'online') && left > 0) {
      this.#follow();
      return;
    }
    this.#clearCountdown();
    this.#show(this.#unconfirmedDismissed ? HIDDEN : { kind: 'unconfirmed', pending: false });
    this.#scheduleRetry();
  }

  /** One silent second attempt of a failed read, `delay` later. */
  #retryOnce(reason: CheckReason, delay: number): void {
    this.#clearCountdown();
    this.#countdown = this.#options.timers.setTimeout(() => {
      this.#countdown = undefined;
      void this.#check(reason);
    }, delay);
  }

  /** The next automatic retry after a failed check, backing off up to {@link RETRY_MAX_MS}. */
  #scheduleRetry(): void {
    const delay = this.#retryDelay;
    this.#retryDelay = Math.min(delay * 2, RETRY_MAX_MS);
    this.#countdown = this.#options.timers.setTimeout(() => {
      this.#countdown = undefined;
      void this.#check('automatic');
    }, delay);
  }

  #end(): void {
    this.stop();
    this.#show(HIDDEN);
    this.#options.sessionEnded();
  }

  /** The next check: two minutes before the end, or at the end when the window has begun. */
  #schedule(): void {
    this.#clearCountdown();
    if (this.#endsAt === null) {
      return;
    }
    const left = this.#endsAt - this.#options.monotonicNow();
    const reason: CheckReason = left > WARNING_WINDOW_MS ? 'warning' : 'zero';
    const delay = reason === 'warning' ? left - WARNING_WINDOW_MS : left;
    this.#countdown = this.#options.timers.setTimeout(() => {
      this.#countdown = undefined;
      void this.#check(reason);
    }, Math.max(delay, MINIMUM_RECHECK_MS));
  }

  #clearCountdown(): void {
    if (this.#countdown !== undefined) {
      this.#options.timers.clearTimeout(this.#countdown);
      this.#countdown = undefined;
    }
  }

  #resetWatchdog(): void {
    this.#lastWall = this.#options.wallNow();
    this.#lastMonotonic = this.#options.monotonicNow();
  }

  /**
   * The timer-drift watchdog: a wake when the browser's wall clock went back, advanced far more
   * than one period, or ran ahead of the monotonic clock by more than the threshold.
   */
  #tick(): void {
    const wall = this.#options.wallNow();
    const monotonic = this.#options.monotonicNow();
    const wallElapsed = wall - this.#lastWall;
    const monotonicElapsed = monotonic - this.#lastMonotonic;
    this.#lastWall = wall;
    this.#lastMonotonic = monotonic;
    const woke =
      wallElapsed < 0 ||
      wallElapsed > WATCHDOG_INTERVAL_MS + DRIFT_THRESHOLD_MS ||
      wallElapsed - monotonicElapsed > DRIFT_THRESHOLD_MS;
    if (woke && this.#options.isVisible()) {
      this.resume();
    }
  }

  #show(view: IdleView): void {
    this.#view = view;
    this.#options.render(view);
  }
}
