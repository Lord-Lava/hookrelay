// The end of the waitlist, from ./waitlist-end.json: the one source for the form's page, the build and the
// Worker (ADR-042, amendment "the end of the waitlist"). Without dates (both null) nothing ends; production
// refuses that.
import listed from './waitlist-end.json' with { type: 'json' };

const HOUR = 3_600_000;
const DAY = 24 * HOUR;

/** The committed file, unchecked: parseWaitlistEnd checks it wherever it is used. */
export const listedWaitlistEnd: unknown = listed;

/** Instants in UTC epoch milliseconds. Each is the first one at which the rule holds. */
export interface WaitlistEnd {
  /** No sign-up is taken and no mail leaves any more. */
  signUpsEnd: number;
  /** The last confirmation link has expired: a link lives 48 hours, and none is issued after signUpsEnd. */
  confirmationsEnd: number;
  /** The daily cleanup deletes everything. Two of its runs fit before deletedBy, so one may fail. */
  deletionStarts: number;
  /** Links are answered also without the database from here on: after the first of those runs, before the second. */
  storageEnds: number;
  /** Nothing is stored any more. */
  deletedBy: number;
  /** The day before each boundary, in the boundary's own time zone, as the page names it. */
  lastSignUpDay: string;
  lastStorageDay: string;
}

/**
 * The decided end of the storage. A date before it is refused, because deleting too early cannot be undone and a
 * wrong year or month looks like any other date. To end earlier on purpose, change this too.
 */
const EARLIEST_DELETION = Date.UTC(2027, 3, 26, 10);

export const CONFIRMATION_LINK_MS = 48 * HOUR;

/** An instant with an explicit offset, at midnight there: the end of one day and the start of the next. */
const MIDNIGHT = /^(\d{4}-\d{2}-\d{2})T00:00:00(Z|[+-](?:0\d|1[0-4]):(?:00|15|30|45))$/;

/** Checks the dates; throws an Error that says what is wrong. Null when the file names none. */
export function parseWaitlistEnd(value: unknown): WaitlistEnd | null {
  const fail = (problem: string): never => {
    throw new Error(`waitlist-end.json: ${problem}`);
  };
  if (typeof value !== 'object' || value === null || Array.isArray(value)) return fail('not an object');
  const { $comment: _comment, signUpsEnd, deletedBy, ...rest } = value as Record<string, unknown>;
  if (Object.keys(rest).length > 0) return fail(`unknown field ${Object.keys(rest)[0]}`);
  if (signUpsEnd === null && deletedBy === null) return null;
  const read = (name: string, text: unknown): { at: number; day: string } => {
    const match = typeof text === 'string' ? MIDNIGHT.exec(text) : null;
    const at = match === null ? Number.NaN : Date.parse(match[0]);
    const date = match === null ? Number.NaN : Date.parse(`${match[1]}T00:00:00Z`);
    // Date.parse takes 31 April for 1 May.
    if (match === null || !Number.isFinite(at) || new Date(date).toISOString().slice(0, 10) !== match[1]) return fail(`${name} must be a midnight with its offset, such as 2027-04-06T00:00:00+14:00`);
    return { at, day: new Intl.DateTimeFormat('en-GB', { day: 'numeric', month: 'long', year: 'numeric', timeZone: 'UTC' }).format(date - DAY) };
  };
  const end = read('signUpsEnd', signUpsEnd);
  const gone = read('deletedBy', deletedBy);
  if (gone.at < EARLIEST_DELETION) return fail('everything would be deleted before 26 April 2027, the decided day (EARLIEST_DELETION in waitlist-end.ts)');
  const deletionStarts = gone.at - 2 * DAY;
  // Every link has expired and the last unsubscribed entry's own day has passed before the deletion begins.
  if (deletionStarts < end.at + CONFIRMATION_LINK_MS + DAY) return fail('deletedBy must be at least five days after signUpsEnd');
  return {
    signUpsEnd: end.at, confirmationsEnd: end.at + CONFIRMATION_LINK_MS, deletionStarts, storageEnds: deletionStarts + DAY, deletedBy: gone.at,
    lastSignUpDay: end.day, lastStorageDay: gone.day,
  };
}

/** "10:00 UTC", the time of day of an instant. */
export const utcTime = (at: number): string => `${new Date(at).toISOString().slice(11, 16)} UTC`;
