import { parseKeysetPage, single } from '#lib/paging.ts';
import type { Checked, KeysetPage, Query } from '#lib/paging.ts';

/**
 * The filters of the deliveries page (docs/FRONTEND_PLAN.md F.6 D and H.1, design E.16): the six
 * `Delivery.status` values ("Dead-lettered" is the dead-letter view), an endpoint ID and a created
 * range. The browser converts the form's `datetime-local` values to UTC ISO-8601 instants
 * ({@link localDateTimeToUtcIso}); the page receives only those instants and validates every value
 * here before it reaches a backend query string. Pure; safe for client components.
 */

export const DELIVERY_STATUSES = ['PENDING', 'IN_PROGRESS', 'RETRY_SCHEDULED', 'DELIVERED', 'DEAD_LETTERED', 'CANCELLED'] as const;

export type DeliveryStatus = (typeof DELIVERY_STATUSES)[number];

export function isDeliveryStatus(value: string): value is DeliveryStatus {
  return (DELIVERY_STATUSES as readonly string[]).includes(value);
}

const UUID = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i;

export function isUuid(value: string): boolean {
  return UUID.test(value);
}

/** An ISO-8601 instant with a zone designator (the backend's `date-time`), years 1 to 9999. */
const INSTANT = /^([0-9]{4})-([0-9]{2})-([0-9]{2})T([0-9]{2}):([0-9]{2})(?::([0-9]{2})(?:\.[0-9]{1,9})?)?(Z|[+-]([0-9]{2}):([0-9]{2}))$/;

/** Whether a text is a real instant: every field in range, the day within its month. */
export function isInstant(value: string): boolean {
  const match = INSTANT.exec(value);
  if (match === null) {
    return false;
  }
  const [year, month, day, hour, minute, second] = [1, 2, 3, 4, 5, 6].map((index) => Number(match[index] ?? '0')) as [
    number,
    number,
    number,
    number,
    number,
    number,
  ];
  const offsetHours = Number(match[8] ?? '0');
  const offsetMinutes = Number(match[9] ?? '0');
  if (year < 1 || month < 1 || month > 12 || hour > 23 || minute > 59 || second > 59 || offsetHours > 23 || offsetMinutes > 59) {
    return false;
  }
  const date = new Date(Date.UTC(2000, month - 1, day));
  date.setUTCFullYear(year);
  return date.getUTCMonth() === month - 1 && date.getUTCDate() === day;
}

export interface DeliveryFilters {
  readonly status?: DeliveryStatus;
  readonly endpointId?: string;
  readonly createdAfter?: string;
  readonly createdBefore?: string;
}

export const FILTER_NAMES = ['status', 'endpointId', 'createdAfter', 'createdBefore'] as const;

/**
 * The filters of a page's query. An empty value is no filter (an untouched form field); anything
 * else must be valid, and `createdAfter` must be earlier than `createdBefore` (the backend's rule).
 */
export function parseDeliveryFilters(query: Query): Checked<DeliveryFilters> {
  const errors: Record<string, string> = {};
  const filters: { status?: DeliveryStatus; endpointId?: string; createdAfter?: string; createdBefore?: string } = {};
  const read = (name: (typeof FILTER_NAMES)[number]): string | undefined | null => {
    const value = single(query, name);
    return value === '' ? undefined : value;
  };
  const status = read('status');
  if (status !== undefined) {
    if (status !== null && isDeliveryStatus(status)) {
      filters.status = status;
    } else {
      errors['status'] = 'Choose one of the listed statuses.';
    }
  }
  const endpointId = read('endpointId');
  if (endpointId !== undefined) {
    if (endpointId !== null && isUuid(endpointId)) {
      filters.endpointId = endpointId.toLowerCase();
    } else {
      errors['endpointId'] = 'Enter an endpoint ID, a UUID such as 7c4d2e10-8a3b-4f5c-9e61-0b2d4a6c8e1f.';
    }
  }
  for (const name of ['createdAfter', 'createdBefore'] as const) {
    const value = read(name);
    if (value === undefined) {
      continue;
    }
    if (value !== null && isInstant(value)) {
      filters[name] = value;
    } else {
      errors[name] = 'Enter a date and time.';
    }
  }
  if (filters.createdAfter !== undefined && filters.createdBefore !== undefined && Date.parse(filters.createdAfter) >= Date.parse(filters.createdBefore)) {
    errors['createdBefore'] = 'Choose an end after the start.';
  }
  return Object.keys(errors).length > 0 ? { ok: false, errors } : { ok: true, value: filters };
}

/** The filters as query parameters, in a fixed order (absent ones left out). */
export function filterParams(filters: DeliveryFilters): Record<string, string> {
  const params: Record<string, string> = {};
  for (const name of FILTER_NAMES) {
    const value = filters[name];
    if (value !== undefined) {
      params[name] = value;
    }
  }
  return params;
}

/** How many filters are set ("Filters (2 active)", design E.24). */
export function activeFilterCount(filters: DeliveryFilters): number {
  return Object.keys(filterParams(filters)).length;
}

const LOCAL_DATE_TIME = /^([0-9]{4})-([0-9]{2})-([0-9]{2})T([0-9]{2}):([0-9]{2})(?::([0-9]{2}))?$/;

interface WallTime {
  readonly year: number;
  readonly month: number;
  readonly day: number;
  readonly hour: number;
  readonly minute: number;
  readonly second: number;
}

/** The wall-clock time of an instant in a time zone. */
function wallTime(epochMs: number, timeZone: string): WallTime {
  const parts = new Intl.DateTimeFormat('en-US', {
    timeZone,
    hourCycle: 'h23',
    year: 'numeric',
    month: 'numeric',
    day: 'numeric',
    hour: 'numeric',
    minute: 'numeric',
    second: 'numeric',
    era: 'short',
  }).formatToParts(new Date(epochMs));
  const part = (type: Intl.DateTimeFormatPartTypes): number => Number(parts.find((entry) => entry.type === type)?.value ?? 'NaN');
  const era = parts.find((entry) => entry.type === 'era')?.value ?? 'AD';
  const year = part('year');
  return {
    year: era.startsWith('B') ? 1 - year : year,
    month: part('month'),
    day: part('day'),
    hour: part('hour'),
    minute: part('minute'),
    second: part('second'),
  };
}

function utcOf(time: WallTime): number {
  const date = new Date(Date.UTC(2000, time.month - 1, time.day, time.hour, time.minute, time.second));
  date.setUTCFullYear(time.year);
  return date.getTime();
}

/** The zone's offset from UTC at an instant, in milliseconds. */
function offsetAt(epochMs: number, timeZone: string): number {
  const whole = Math.floor(epochMs / 1000) * 1000;
  return utcOf(wallTime(whole, timeZone)) - whole;
}

/**
 * A `datetime-local` value (`2026-12-08T15:45`, optionally with seconds) as the UTC ISO-8601
 * instant it names in `timeZone` (the browser's, `Intl.DateTimeFormat().resolvedOptions()`).
 * A wall time that a daylight-saving change skips is taken with the offset before the change;
 * `null` for a malformed value.
 */
export function localDateTimeToUtcIso(local: string, timeZone: string): string | null {
  const match = LOCAL_DATE_TIME.exec(local);
  if (match === null) {
    return null;
  }
  const [year, month, day, hour, minute, second] = [1, 2, 3, 4, 5, 6].map((index) => Number(match[index] ?? '0')) as [
    number,
    number,
    number,
    number,
    number,
    number,
  ];
  if (!isInstant(`${match[1]}-${match[2]}-${match[3]}T${match[4]}:${match[5]}:${String(second).padStart(2, '0')}Z`)) {
    return null;
  }
  // The wall time read as UTC, moved by the zone's offset; near a change of offset the first guess
  // uses the wrong side's offset, so the offset at the guess decides once more.
  const asUtc = utcOf({ year, month, day, hour, minute, second });
  const guess = asUtc - offsetAt(asUtc, timeZone);
  const corrected = asUtc - offsetAt(guess, timeZone);
  const instant = corrected !== guess && asUtc - offsetAt(corrected, timeZone) === corrected ? corrected : guess;
  return new Date(instant).toISOString();
}

const pad = (value: number, length = 2): string => String(value).padStart(length, '0');

/** A UTC ISO-8601 instant as the `datetime-local` value of `timeZone` (seconds only when not zero). */
export function utcIsoToLocalDateTime(iso: string, timeZone: string): string | null {
  if (!isInstant(iso)) {
    return null;
  }
  const time = wallTime(Date.parse(iso), timeZone);
  const base = `${pad(time.year, 4)}-${pad(time.month)}-${pad(time.day)}T${pad(time.hour)}:${pad(time.minute)}`;
  return time.second === 0 ? base : `${base}:${pad(time.second)}`;
}

/**
 * The UTC instant a created-range filter's hidden field sends: the converted control value once the
 * user has changed it (empty when cleared), else the current value of the URL, but only when it is
 * an instant, so a refused value is not sent again and the form can fix it (F.6 UI review U5).
 */
export function sentInstant(local: string | null, current: string, timeZone: string | null): string {
  if (local === null || timeZone === null) {
    return isInstant(current) ? current : '';
  }
  return local === '' ? '' : (localDateTimeToUtcIso(local, timeZone) ?? '');
}

/** The deliveries list's query, checked: the filters, the keyset page and what the page shows. */
export interface DeliveriesQuery {
  readonly filters: Checked<DeliveryFilters>;
  readonly page: Checked<KeysetPage>;
  /** The filters' errors only, each shown at its field with the error summary. */
  readonly fieldErrors: Readonly<Record<string, string>>;
  /**
   * A malformed `cursor` or an out-of-range `limit`: no field holds them, so the page shows "This
   * page link is no longer valid" with "First page" instead of an error summary (F.7 UI review).
   */
  readonly pageLinkInvalid: boolean;
  /** The page size of the form and the links: the query's when valid, else the default. */
  readonly limit: number;
}

export function checkDeliveriesQuery(query: Query, defaultLimit: number): DeliveriesQuery {
  const filters = parseDeliveryFilters(query);
  const page = parseKeysetPage(query, { defaultLimit });
  return {
    filters,
    page,
    fieldErrors: filters.ok ? {} : filters.errors,
    pageLinkInvalid: !page.ok,
    limit: page.ok ? page.value.limit : defaultLimit,
  };
}
