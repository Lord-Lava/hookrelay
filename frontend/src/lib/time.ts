/**
 * Date and time text of the dashboard (docs/design/dashboard.md section F.4, decisions D-UI5 and
 * Q-D3): fixed en-GB patterns with a 24-hour clock, rendered in the browser's time zone, and the
 * exact UTC text that the server and the first client render show, so hydration never differs.
 * Pure functions: the clock and the time zone are parameters (testability rule).
 */

const EXACT: Intl.DateTimeFormatOptions = {
  day: 'numeric',
  month: 'short',
  year: 'numeric',
  hour: '2-digit',
  minute: '2-digit',
  second: '2-digit',
  hourCycle: 'h23',
};

const ZONED_INSTANT = /^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}(?:\.\d{1,9})?(?:Z|[+-]\d{2}:\d{2})$/;

const SECOND_MS = 1000;
const MINUTE_MS = 60 * SECOND_MS;
const HOUR_MS = 60 * MINUTE_MS;
const DAY_MS = 24 * HOUR_MS;

/** Milliseconds since the epoch of an ISO-8601 instant with a zone designator; refuses anything else. */
export function parseInstant(instant: string): number {
  const milliseconds = ZONED_INSTANT.test(instant) ? Date.parse(instant) : Number.NaN;
  if (Number.isNaN(milliseconds)) {
    throw new RangeError('instant must be an ISO-8601 date-time with a zone designator');
  }
  return milliseconds;
}

/** "8 Dec 2026, 10:15:30 UTC": the server-rendered and no-JavaScript text of every timestamp. */
export function formatUtcExact(instant: string): string {
  const text = new Intl.DateTimeFormat('en-GB', { ...EXACT, timeZone: 'UTC' }).format(parseInstant(instant));
  return `${text} UTC`;
}

/**
 * `formatUtcExact` as the two lines a list shows it in: the date with its comma and the time with
 * " UTC" ("8 Dec 2026," and "10:15:30 UTC"), so the server's text fits the width of a list's
 * relative times. Joined with a space they are `formatUtcExact`'s text.
 */
export function formatUtcExactLines(instant: string): readonly [date: string, time: string] {
  const text = formatUtcExact(instant);
  const comma = text.indexOf(', ');
  return comma < 0 ? [text, ''] : [text.slice(0, comma + 1), text.slice(comma + 2)];
}

/** "8 Dec 2026, 15:45:30 GMT+5:30": the exact local time with its UTC offset (detail pages). */
export function formatLocalExact(instant: string, timeZone?: string): string {
  return new Intl.DateTimeFormat('en-GB', {
    ...EXACT,
    timeZoneName: 'shortOffset',
    ...(timeZone === undefined ? {} : { timeZone }),
  }).format(parseInstant(instant));
}

/** "<exact local> · <exact UTC>": the tooltip of a relative time in a list. */
export function formatTooltip(instant: string, timeZone?: string): string {
  return `${formatLocalExact(instant, timeZone)} · ${formatUtcExact(instant)}`;
}

export interface RelativeOptions {
  /** The browser's time zone by default. */
  readonly timeZone?: string;
  /**
   * Whether the instant is a past event (created, joined), which is the default: up to a minute in
   * the future it still reads "just now", to absorb clock skew. False for deadlines (expiries).
   */
  readonly past?: boolean;
}

/**
 * The relative text of a list timestamp (section F.4's thresholds): "just now" within a minute,
 * whole minutes, hours and days up to six days, then the local day and month, with the year when
 * it is not the current local year.
 */
export function formatRelative(instant: string, now: number, options: RelativeOptions = {}): string {
  const { timeZone, past = true } = options;
  const at = parseInstant(instant);
  const difference = at - now;
  const distance = Math.abs(difference);
  const relative = new Intl.RelativeTimeFormat('en-GB', { numeric: 'always', style: 'short' });
  if (distance < MINUTE_MS || (past && difference > 0 && difference <= MINUTE_MS)) {
    return difference > 0 && !past ? 'in under a minute' : 'just now';
  }
  const sign = difference > 0 ? 1 : -1;
  if (distance < HOUR_MS) {
    return relative.format(sign * Math.floor(distance / MINUTE_MS), 'minute');
  }
  if (distance < DAY_MS) {
    return relative.format(sign * Math.floor(distance / HOUR_MS), 'hour');
  }
  if (distance < 7 * DAY_MS) {
    return relative.format(sign * Math.floor(distance / DAY_MS), 'day');
  }
  const zone = timeZone === undefined ? {} : { timeZone };
  const year = (milliseconds: number): string =>
    new Intl.DateTimeFormat('en-GB', { year: 'numeric', ...zone }).format(milliseconds);
  const sameYear = year(at) === year(now);
  return new Intl.DateTimeFormat('en-GB', {
    day: 'numeric',
    month: 'short',
    ...(sameYear ? {} : { year: 'numeric' }),
    ...zone,
  }).format(at);
}
