import { expect } from '@playwright/test';
import type { Locator, Page } from '@playwright/test';

import { holdsSecret } from './secret-forms.ts';

/**
 * Assertions on values that are, or may hold, a secret: a log, a page, a network body or header, a
 * cookie, a token. Each one asserts a boolean under a fixed message, so a failure never prints the
 * value it looked at (F.7 tests review T9: a failed `expect(log).not.toMatch(JWT_PATTERN)` printed the
 * whole Caddy log, an ID token included, into the run's output). `what` names the value, never quotes
 * it.
 */

/** A pattern's single test, without the state a `g` or `y` flag would keep between calls. */
function matches(text: string, pattern: RegExp): boolean {
  return new RegExp(pattern.source, pattern.flags.replace(/[gy]/g, '')).test(text);
}

/** `text` does not hold `secret`, as written, percent-encoded or form-encoded (./secret-forms.ts). */
export function expectSecretAbsent(text: string, secret: string, what: string): void {
  expect(holdsSecret(text, secret), `${what} holds the secret`).toBe(false);
}

/** `text` holds `expected` as written. */
export function expectTextPresent(text: string, expected: string, what: string): void {
  expect(text.includes(expected), `${what} lacks the expected text`).toBe(true);
}

/** Nothing in `text` matches `pattern` (a token's form, such as a JWT's). */
export function expectNoMatch(text: string, pattern: RegExp, what: string): void {
  expect(matches(text, pattern), `${what} holds a value of the form ${pattern.source}`).toBe(false);
}

/** `value` matches `pattern` as a whole: the form of a secret, checked without showing it. */
export function expectShape(value: string, pattern: RegExp, what: string): void {
  expect(matches(value, new RegExp(`^(?:${pattern.source})$`, pattern.flags)), `${what} does not have the form ${pattern.source}`).toBe(true);
}

/**
 * None of the elements `scope` finds has text holding `secret`, retried as `toHaveCount(0)` is. A
 * locator such as `filter({ hasText: secret })` would name the secret in its own failure message.
 */
export async function expectNoElementHolds(scope: Locator, secret: string, what: string): Promise<void> {
  await expect
    .poll(() => scope.evaluateAll((elements, value) => elements.filter((element) => (element.textContent ?? '').includes(value)).length, secret), {
      message: `${what} holds the secret`,
    })
    .toBe(0);
}

/**
 * The page shows `secret` as the whole text of exactly `times` elements without child elements (as
 * `getByText(secret, { exact: true })` finds it), retried as `toHaveCount` is.
 */
export async function expectShownExactly(page: Page, secret: string, times: number, what: string): Promise<void> {
  await expect
    .poll(
      () =>
        page.evaluate(
          (value) => Array.from(document.body.querySelectorAll('*')).filter((element) => element.childElementCount === 0 && (element.textContent ?? '').trim() === value).length,
          secret,
        ),
      { message: `${what}: the secret is not shown ${times} time(s)` },
    )
    .toBe(times);
}
