import type { Page, TestInfo } from '@playwright/test';

import { expectNoSeriousAxeViolations } from './support.ts';

/**
 * Axe on a state that a typed field or a Server Action's answer produced (FRONTEND_PLAN F.9 M.3).
 * Playwright 1.65.2's Firefox crashes its content process when a full axe-core scan meets typing,
 * or the re-render of a Server Action, in the same document (F.4 to F.7), so F.4 to F.7 scanned
 * those states in Chromium only. Here Chromium scans the live document, and Firefox scans the same
 * state in a fresh document: the live DOM serialized with every field's current value, its scripts
 * removed (nothing hydrates or changes it), served at the page's own URL by the test so that the
 * dashboard's stylesheets and font apply as they do live. A modal dialog keeps its `open`
 * attribute, so it is scanned open (without the top layer's inert background, which axe does not
 * evaluate). The scan is the same `expectNoSeriousAxeViolations`; its label says "snapshot". The
 * page shows the snapshot afterwards, so the caller loads a page again before going on.
 */
export async function expectNoSeriousAxeViolationsInState(page: Page, testInfo: TestInfo, label: string): Promise<'live' | 'snapshot'> {
  if (testInfo.project.name !== 'firefox') {
    await expectNoSeriousAxeViolations(page, testInfo, label);
    return 'live';
  }
  const html = await page.evaluate(() => {
    const clone = document.documentElement.cloneNode(true) as HTMLElement;
    const live = Array.from(document.querySelectorAll('input, textarea, select'));
    const copies = Array.from(clone.querySelectorAll('input, textarea, select'));
    live.forEach((field, index) => {
      const copy = copies[index];
      if (copy === undefined) {
        return;
      }
      if (field instanceof HTMLInputElement) {
        if (field.type === 'checkbox' || field.type === 'radio') {
          copy.toggleAttribute('checked', field.checked);
        } else {
          copy.setAttribute('value', field.value);
        }
      } else if (field instanceof HTMLTextAreaElement) {
        copy.textContent = field.value;
      } else if (field instanceof HTMLSelectElement && copy instanceof HTMLSelectElement) {
        Array.from(copy.options).forEach((option, position) => option.toggleAttribute('selected', field.options[position]?.selected === true));
      }
    });
    for (const element of Array.from(clone.querySelectorAll('script, link[rel="modulepreload"], link[as="script"]'))) {
      element.remove();
    }
    return `<!DOCTYPE html>\n${clone.outerHTML}`;
  });
  const url = new URL(page.url());
  url.hash = '';
  // Only the next navigation gets the snapshot: the idle warning's Server Actions POST to the same URL.
  let served = false;
  await page.route(
    (candidate) => candidate.href === url.href,
    async (route) => {
      if (served || route.request().method() !== 'GET') {
        await route.fallback();
        return;
      }
      served = true;
      await route.fulfill({ status: 200, contentType: 'text/html; charset=utf-8', body: html });
    },
  );
  await page.goto(url.href);
  await expectNoSeriousAxeViolations(page, testInfo, `${label} (snapshot)`);
  return 'snapshot';
}
