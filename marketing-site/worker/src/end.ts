// The end of the waitlist in the Worker (ADR-042, amendment "the end of the waitlist"; the dates and what
// follows from them: src/config/waitlist-end.ts). The clock decides, so the end needs no deploy.
import type { WaitlistEnd } from '../../src/config/waitlist-end.ts';
import type { Config } from './config.ts';
import { HttpError } from './http.ts';

/**
 * The time a tester claims for one request, where the configuration has END_TEST_HEADER=on. There the end does
 * not come by itself: without the header the waitlist counts as open and nothing is deleted, so the preview and
 * the workerd suite work on every day. Production refuses the setting (src/config.ts checkVars) and
 * ignores the header.
 */
export const TEST_TIME_HEADER = 'X-Waitlist-Test-Time';

type Boundary = 'signUpsEnd' | 'deletionStarts' | 'storageEnds' | 'deletedBy';

/** Whether a boundary is reached at `now`; a time that is no finite number reaches none. With the test setting only a request that names a time can reach one. */
export function reached(config: Config, boundary: Boundary, now: number, request?: Request): boolean {
  const end: WaitlistEnd | null = config.end;
  if (end === null) return false;
  if (!config.testEndHeader) return Number.isFinite(now) && now >= end[boundary];
  const claimed = Date.parse(request?.headers.get(TEST_TIME_HEADER) ?? '');
  return Number.isFinite(claimed) && claimed >= end[boundary];
}

/** 410: the waitlist is gone for good, for everybody, and nothing of the request is read or stored. */
export function requireOpen(config: Config, now: number, request: Request): void {
  if (reached(config, 'signUpsEnd', now, request)) throw new HttpError(410, 'waitlist-closed');
}
