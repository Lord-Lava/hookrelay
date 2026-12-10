/**
 * The two paging styles of docs/FRONTEND_PLAN.md F.6 H.1, validated before any value reaches a
 * backend query string:
 *   - keyset (deliveries, attempts, cycles, event deliveries): `limit` 1..100, always sent, and the
 *     opaque `cursor` (at most 128 characters of `[A-Za-z0-9_-]`, docs/openapi.yaml `cursor`) passed
 *     back unchanged with the same filters; no totals;
 *   - offset (endpoints, subscriptions): `page` (an integer of at least 0, default 0) and `size`
 *     (1..100), always sent; `total` drives "Page N of M".
 * A page's query parameters arrive as untrusted strings; an invalid one is a form error, never a
 * request. Pure; safe for client components.
 */

export const LIMIT_MIN = 1;
export const LIMIT_MAX = 100;
export const CURSOR_MAX_LENGTH = 128;

/** The page sizes of docs/FRONTEND_PLAN.md section 6 and F.6 H.1. */
export const PAGE_SIZES = {
  deliveries: 20,
  eventDeliveries: 20,
  attempts: 50,
  cycles: 50,
  endpoints: 20,
  subscriptions: 50,
  /** The endpoint choices of the deliveries filter (design decision Q-D6). */
  endpointChoices: 100,
  /** The recent dead letters of the project overview (design E.10). */
  recentDeadLetters: 5,
} as const;

const CURSOR = /^[A-Za-z0-9_-]{1,128}$/;
/** A decimal integer without sign, leading zeros or exponent, short enough to stay exact. */
const INTEGER = /^(?:0|[1-9][0-9]{0,8})$/;

/** A page's `searchParams` as Next.js passes them. */
export type Query = Readonly<Record<string, string | readonly string[] | undefined>>;

/** A validated value, or the field errors keyed by the query parameter's name. */
export type Checked<T> = { readonly ok: true; readonly value: T } | { readonly ok: false; readonly errors: Readonly<Record<string, string>> };

/** One value of a parameter: absent, the value, or `null` when it is repeated (never valid). */
export function single(query: Query, name: string): string | undefined | null {
  const value = query[name];
  if (value === undefined) {
    return undefined;
  }
  if (typeof value === 'string') {
    return value;
  }
  return value.length === 1 ? (value[0] ?? null) : null;
}

/** An integer parameter within bounds, the default when absent; `null` when malformed or out of range. */
function integer(value: string | undefined | null, fallback: number, minimum: number, maximum: number): number | null {
  if (value === undefined) {
    return fallback;
  }
  if (value === null || !INTEGER.test(value)) {
    return null;
  }
  const parsed = Number(value);
  return parsed >= minimum && parsed <= maximum ? parsed : null;
}

export function isCursor(value: string): boolean {
  return CURSOR.test(value);
}

export function isLimit(value: number): boolean {
  return Number.isInteger(value) && value >= LIMIT_MIN && value <= LIMIT_MAX;
}

export interface KeysetPage {
  readonly limit: number;
  readonly cursor?: string;
}

export interface KeysetParams {
  readonly defaultLimit: number;
  /** The page's parameter names; a page with two lists (attempts and cycles) names them apart. */
  readonly limitParam?: string;
  readonly cursorParam?: string;
}

/** A keyset page of a page's query: `limit` 1..100 (the default when absent) and a well-formed cursor. */
export function parseKeysetPage(query: Query, { defaultLimit, limitParam = 'limit', cursorParam = 'cursor' }: KeysetParams): Checked<KeysetPage> {
  const errors: Record<string, string> = {};
  const limit = integer(single(query, limitParam), defaultLimit, LIMIT_MIN, LIMIT_MAX);
  if (limit === null) {
    errors[limitParam] = `Use a page size from ${LIMIT_MIN} to ${LIMIT_MAX}.`;
  }
  const cursor = single(query, cursorParam);
  if (cursor === null || (cursor !== undefined && !isCursor(cursor))) {
    errors[cursorParam] = 'This page link is no longer valid.';
  }
  if (limit === null || Object.keys(errors).length > 0) {
    return { ok: false, errors };
  }
  return { ok: true, value: cursor === undefined || cursor === null ? { limit } : { limit, cursor } };
}

export interface OffsetPage {
  readonly page: number;
  readonly size: number;
}

export interface OffsetParams {
  readonly defaultSize: number;
  readonly pageParam?: string;
  readonly sizeParam?: string;
}

/** The largest page number the parser accepts; the backend answers an empty page beyond the last. */
const PAGE_MAX = 999_999_999;

/** An offset page of a page's query: `page` of at least 0 (default 0) and `size` 1..100 (the default when absent). */
export function parseOffsetPage(query: Query, { defaultSize, pageParam = 'page', sizeParam = 'size' }: OffsetParams): Checked<OffsetPage> {
  const errors: Record<string, string> = {};
  const page = integer(single(query, pageParam), 0, 0, PAGE_MAX);
  if (page === null) {
    errors[pageParam] = 'Use a page number of 0 or more.';
  }
  const size = integer(single(query, sizeParam), defaultSize, LIMIT_MIN, LIMIT_MAX);
  if (size === null) {
    errors[sizeParam] = `Use a page size from ${LIMIT_MIN} to ${LIMIT_MAX}.`;
  }
  return page === null || size === null ? { ok: false, errors } : { ok: true, value: { page, size } };
}

/**
 * The query of a keyset request: `limit` always (the list's default when the page gives none), the
 * cursor unchanged, then the filters the cursor is bound to. Invalid values throw: nothing
 * unchecked is ever sent.
 */
export function keysetSearch(page: { readonly limit?: number; readonly cursor?: string | undefined }, defaultLimit: number, filters: Readonly<Record<string, string>> = {}): URLSearchParams {
  const limit = page.limit ?? defaultLimit;
  if (!isLimit(limit)) {
    throw new TypeError('keysetSearch: limit outside 1..100');
  }
  if (page.cursor !== undefined && !isCursor(page.cursor)) {
    throw new TypeError('keysetSearch: malformed cursor');
  }
  const search = new URLSearchParams({ limit: String(limit) });
  if (page.cursor !== undefined) {
    search.set('cursor', page.cursor);
  }
  for (const [name, value] of Object.entries(filters)) {
    search.set(name, value);
  }
  return search;
}

/** The query of an offset request: `page` and `size` always (0 and the list's default when absent). */
export function offsetSearch(page: { readonly page?: number; readonly size?: number }, defaultSize: number): URLSearchParams {
  const number = page.page ?? 0;
  const size = page.size ?? defaultSize;
  if (!Number.isInteger(number) || number < 0 || number > PAGE_MAX) {
    throw new TypeError('offsetSearch: page is not an integer of at least 0');
  }
  if (!isLimit(size)) {
    throw new TypeError('offsetSearch: size outside 1..100');
  }
  return new URLSearchParams({ page: String(number), size: String(size) });
}

/** "Page N of M": the number of pages of a list (at least 1, so an empty list is page 1 of 1). */
export function pageCount(total: number, size: number): number {
  return Math.max(1, Math.ceil(total / size));
}

/** The last page's number (0-based) of a list, where a link from beyond the last page leads. */
export function lastPage(total: number, size: number): number {
  return pageCount(total, size) - 1;
}

/** Whether a page lies beyond the list's last page (it would show an empty table). */
export function isBeyondLastPage(page: number, size: number, total: number): boolean {
  return page > lastPage(total, size);
}

/** The parts of a keyset page's link (`KeysetPager`). */
export interface KeysetLink {
  readonly path: string;
  readonly limit: number;
  readonly filters: Readonly<Record<string, string>>;
  readonly limitParam: string;
  readonly cursorParam: string;
  /** `#cycles`: the link returns to its list's section (F.6 UI review U8); empty for none. */
  readonly fragment: string;
}

/** A keyset page's link: the explicit limit, the filters, the cursor when given, and the fragment. */
export function keysetHref({ path, limit, filters, limitParam, cursorParam, fragment }: KeysetLink, cursor?: string): string {
  const query = new URLSearchParams({ [limitParam]: String(limit), ...filters });
  if (cursor !== undefined) {
    query.set(cursorParam, cursor);
  }
  return `${path}?${query.toString()}${fragment}`;
}
