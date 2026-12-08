import 'server-only';

/**
 * Error identity across Next.js bundles. Next.js evaluates a server module once per bundle:
 * `instrumentation.ts`, every route handler and every page get their own copy of `src/server/**`,
 * and only `globalThis` is shared (ADR-037 note 3). `register()` creates the process's Bff from the
 * instrumentation copy, so a route handler or a page catches errors made by a copy of a class that
 * it did not import, and `instanceof` is false for them. Each error class of the BFF therefore
 * carries its kind under one symbol of the global registry (`Symbol.for`, the same symbol in every
 * copy), and code tests a caught error only with the guard that the class's module exports,
 * never with `instanceof` (an ESLint `no-restricted-syntax` rule enforces it).
 */

const ERROR_KIND = Symbol.for('hookrelay.dashboard.error-kind');

/** Every error class of the BFF; eslint.config.mjs forbids `instanceof` with each of them. */
export const ERROR_KINDS = [
  'BackendError',
  'ConfigError',
  'OidcGrantError',
  'RefreshUnavailableError',
  'SessionEndedError',
] as const;

export type ErrorKind = (typeof ERROR_KINDS)[number];

/** Marks `error` as one of `kind`; called by the constructor of each error class. */
export function markErrorKind(error: Error, kind: ErrorKind): void {
  Object.defineProperty(error, ERROR_KIND, { value: kind, enumerable: false, writable: false, configurable: false });
}

/** Whether `value` was created by any copy of the error class of `kind`. */
export function hasErrorKind(value: unknown, kind: ErrorKind): boolean {
  return value instanceof Error && Object.getOwnPropertyDescriptor(value, ERROR_KIND)?.value === kind;
}
