import { expect } from '@playwright/test';
import type { Page } from '@playwright/test';

import { DASHBOARD } from './support.ts';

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
