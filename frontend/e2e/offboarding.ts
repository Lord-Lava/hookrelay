import { expect } from '@playwright/test';
import type { BrowserContext, Page } from '@playwright/test';

import { DASHBOARD, waitForIdleRead } from './support.ts';

/**
 * Helpers of the F.7 journeys (account deletion, organization deactivation): a Server Action request
 * captured in the browser without reaching the server, for the crafted-call tests of FRONTEND_PLAN
 * F.7 M.2, as e2e/organizations.spec.ts captures the rename action.
 */

export interface CapturedAction {
  readonly actionId: string;
  readonly contentType: string;
  readonly routerStateTree: string | undefined;
  readonly body: Buffer;
}

/**
 * Runs `submit` on the page at `path` and captures the Server Action request it sends (its real
 * Next-Action ID, encoding and body), aborting it so the server never sees it.
 */
export async function captureAction(page: Page, path: string, submit: () => Promise<void>): Promise<CapturedAction> {
  let captured: CapturedAction | undefined;
  await waitForIdleRead(page);
  await page.route(`${DASHBOARD}${path}`, async (route) => {
    const headers = route.request().headers();
    if (route.request().method() === 'POST' && headers['next-action'] !== undefined) {
      captured = {
        actionId: headers['next-action'],
        contentType: headers['content-type'] ?? '',
        routerStateTree: headers['next-router-state-tree'],
        body: route.request().postDataBuffer() ?? Buffer.alloc(0),
      };
      await route.abort();
      return;
    }
    await route.continue();
  });
  await submit();
  await expect.poll(() => captured !== undefined).toBe(true);
  await page.unroute(`${DASHBOARD}${path}`);
  return captured as CapturedAction;
}

/** The headers that replay a captured action with the dashboard's own Origin. */
export function actionHeaders(action: CapturedAction): Record<string, string> {
  return {
    Origin: DASHBOARD,
    'Next-Action': action.actionId,
    'Content-Type': action.contentType,
    Accept: 'text/x-component',
    ...(action.routerStateTree === undefined ? {} : { 'Next-Router-State-Tree': action.routerStateTree }),
  };
}

/** The cookies of a signed-in browser, which an accepted deletion clears (dal/account-actions.ts). */
const SIGNED_IN_COOKIES = ['__Host-hr_session', '__Host-hr_login', '__Host-hr_invite'] as const;

/**
 * Whether an answer's Set-Cookie headers (`headersArray()` entries; Firefox joins repeated headers
 * with a newline) clear each signed-in cookie: empty, Max-Age=0, Path=/ and Secure, as a `__Host-`
 * deletion must be (F.7 tests review T7). A boolean, so a failure never prints a cookie's value.
 */
export function clearsSignedInCookies(headers: readonly { readonly name: string; readonly value: string }[]): boolean {
  const lines = headers.filter((header) => header.name.toLowerCase() === 'set-cookie').flatMap((header) => header.value.split('\n'));
  return SIGNED_IN_COOKIES.every((name) =>
    lines.some((line) => line.startsWith(`${name}=;`) && /;\s*max-age=0(;|$)/i.test(line) && /;\s*path=\/(;|$)/i.test(line) && /;\s*secure(;|$)/i.test(line)),
  );
}

/** The signed-in cookies the browser still holds, by name only. */
export async function heldSignedInCookies(context: BrowserContext): Promise<string[]> {
  return (await context.cookies(DASHBOARD)).map((cookie) => cookie.name).filter((name) => (SIGNED_IN_COOKIES as readonly string[]).includes(name));
}
