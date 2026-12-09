/**
 * Pure formatting helpers (docs/FRONTEND_PLAN.md section 5.2). No floating-point value is ever
 * created from a money amount, and an instant without a zone designator is refused, not guessed.
 */

const RUPEES = new Intl.NumberFormat('en-IN', {
  style: 'currency',
  currency: 'INR',
  minimumFractionDigits: 0,
  maximumFractionDigits: 0,
});

const ZONED_INSTANT = /^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}(?:\.\d{1,9})?(?:Z|[+-]\d{2}:\d{2})$/;

/**
 * Formats an integer amount of paise as rupees, for example 149900 as "₹1,499.00" (F.8 H.3):
 * integer division and remainder on a BigInt, the formatter on the absolute rupee part, the
 * remainder appended as two digits, and a leading "-" for any negative amount.
 */
export function formatPaise(paise: bigint | number): string {
  if (typeof paise === 'number' && !Number.isSafeInteger(paise)) {
    throw new RangeError('paise must be a safe integer');
  }
  const amount = BigInt(paise);
  const negative = amount < 0n;
  const absolute = negative ? -amount : amount;
  const rupees = RUPEES.format(absolute / 100n);
  const remainder = (absolute % 100n).toString().padStart(2, '0');
  return `${negative ? '-' : ''}${rupees}.${remainder}`;
}

/**
 * Formats an ISO-8601 instant that carries its zone ("Z" or an offset) as a UTC timestamp with the
 * "Z" designator, for example "2026-12-07T10:00:00+05:30" as "2026-12-07T04:30:00Z".
 */
export function formatInstant(instant: string): string {
  const milliseconds = ZONED_INSTANT.test(instant) ? Date.parse(instant) : Number.NaN;
  if (Number.isNaN(milliseconds)) {
    throw new RangeError('instant must be an ISO-8601 date-time with a zone designator');
  }
  return new Date(milliseconds).toISOString().replace('.000Z', 'Z');
}

/**
 * "Try again in 1 second." / "Try again in 30 seconds.": the wait of a 429 or 503 (`Retry-After`),
 * singular or plural (F.6 UI review U9; design F.4: singular and plural forms, no "(s)").
 */
export function tryAgainIn(seconds: number): string {
  return `Try again in ${new Intl.NumberFormat('en-IN').format(seconds)} ${seconds === 1 ? 'second' : 'seconds'}.`;
}
