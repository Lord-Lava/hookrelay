import type { Page, TestInfo } from '@playwright/test';

import { serveOnce, snapshotDocument, snapshotUrl } from './snapshot.ts';
import { expectDialogContrastMeasured, expectNoSeriousAxeViolations } from './support.ts';

/**
 * Axe on a state that a typed field or a Server Action's answer produced (FRONTEND_PLAN F.9 M.3).
 * Playwright 1.65.2's Firefox crashes its content process when a full axe-core scan meets typing,
 * or the re-render of a Server Action, in the same document (F.4 to F.7), so F.4 to F.7 scanned
 * those states in Chromium only. Here Chromium scans the live document, and Firefox scans the same
 * state in a fresh document: the live DOM serialized with every field's current value, its scripts
 * removed (nothing hydrates or changes it), served at the page's own URL by the test so that the
 * dashboard's stylesheets and font apply as they do live. A modal dialog keeps its `open`
 * attribute, so it is scanned open (without the top layer's inert background, which axe does not
 * evaluate). The scan is the same `expectNoSeriousAxeViolations`, headings included; its label says
 * "snapshot". The copy has no route announcer (e2e/snapshot.ts). The page shows the snapshot
 * afterwards, so the caller loads a page again before going on.
 */
export async function expectNoSeriousAxeViolationsInState(page: Page, testInfo: TestInfo, label: string): Promise<'live' | 'snapshot'> {
  if (testInfo.project.name !== 'firefox') {
    await expectNoSeriousAxeViolations(page, testInfo, label);
    return 'live';
  }
  // The dialog's own contrast first, while the live page still shows it (support.ts).
  await expectDialogContrastMeasured(page, testInfo, label);
  const html = await snapshotDocument(page);
  const url = snapshotUrl(page);
  await serveOnce(page, url, html);
  await page.goto(url);
  await expectNoSeriousAxeViolations(page, testInfo, `${label} (snapshot)`, { snapshot: true });
  return 'snapshot';
}
