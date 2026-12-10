import type { Page } from '@playwright/test';

/**
 * A static copy of a page's current DOM (FRONTEND_PLAN F.9; every Firefox scan of
 * support.ts, expectNoSeriousAxeViolations, runs on one): the live document
 * serialized with every field's current value written into its markup and its scripts removed, so
 * nothing hydrates or changes it, for serving at the page's own URL where the dashboard's
 * stylesheets and font apply as they do live. What the copy loses: focus and `:focus-visible`, the
 * top layer of a modal dialog (an open `<dialog>` keeps its `open` attribute and shows in the flow),
 * and shadow DOM, Next.js's route announcer (`next-route-announcer`) included, whose shadow root the
 * serialization drops. With `dialogOnly`, the body holds the open dialogs and nothing else, so their
 * colour contrast can be measured without the inert page behind them.
 */
export async function snapshotDocument(page: Page, options: { readonly dialogOnly?: boolean } = {}): Promise<string> {
  return page.evaluate((dialogOnly) => {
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
    if (dialogOnly) {
      const body = clone.querySelector('body');
      const dialogs = Array.from(clone.querySelectorAll('dialog[open]'));
      body?.replaceChildren(...dialogs);
    }
    return `<!DOCTYPE html>\n${clone.outerHTML}`;
  }, options.dialogOnly === true);
}

/**
 * Serves `html` to the next GET of `href` on `page`; every other request goes to the server. The
 * copy is fulfilled with its content type only, without the server's Content-Security-Policy or any
 * other response header, so a style or resource the policy blocks on the live page would still
 * apply in the copy: the copy checks what the page shows, not the policy. The policy is checked on
 * the live page, whose violations `recordCspViolations` (`support.ts`) records before the copy is
 * made, and every response's headers by the header specs.
 */
export async function serveOnce(page: Page, href: string, html: string): Promise<void> {
  let served = false;
  await page.route(
    (candidate) => candidate.href === href,
    async (route) => {
      if (served || route.request().method() !== 'GET') {
        await route.fallback();
        return;
      }
      served = true;
      await route.fulfill({ status: 200, contentType: 'text/html; charset=utf-8', body: html });
    },
  );
}

/** The page's URL without its fragment, where a snapshot is served. */
export function snapshotUrl(page: Page): string {
  const url = new URL(page.url());
  url.hash = '';
  return url.href;
}
