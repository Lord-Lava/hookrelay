import { expect } from '@playwright/test';
import type { Locator, Page } from '@playwright/test';

/**
 * Keyboard-only operation for the journeys of e2e/keyboard.spec.ts (FRONTEND_PLAN F.9 H, design G):
 * focus moves only by Tab and Shift+Tab, controls work only by Enter, Space, typing and Escape, and
 * every element that Tab reaches must show a visible focus indicator. The indicator is the design's
 * focus ring (design C.3: a 2 px outline on `:focus-visible`), read from the computed style of the
 * focused element, so an element whose ring is removed or hidden fails the journey that tabs
 * through it.
 */

/** The most Tab presses a journey may need to reach one control (Q-D8: list timestamps are tab stops). */
const MAX_TAB_STOPS = 120;

interface FocusState {
  /** The focused element as tag, id and accessible text, cut to 60 characters (never a secret: no secret is focusable). */
  readonly description: string;
  readonly ring: boolean;
}

async function focusState(page: Page): Promise<FocusState | null> {
  return page.evaluate(() => {
    const element = document.activeElement;
    // A result that the page focused itself (`tabindex="-1"`, design G "Focus order") is not a Tab
    // stop: the next Tab continues from it.
    if (element === null || element === document.body || element === document.documentElement || element.getAttribute('tabindex') === '-1') {
      return null;
    }
    const style = getComputedStyle(element);
    const name = (element.getAttribute('aria-label') ?? element.textContent ?? '').replace(/\s+/g, ' ').trim().slice(0, 60);
    return {
      description: `${element.tagName.toLowerCase()}${element.id === '' ? '' : `#${element.id}`} "${name}"`,
      // The ring is the outline of globals.css (`:focus-visible`, and `input:focus-within` for the
      // picker button inside a date input, where Chromium matches neither on the input).
      ring: style.outlineStyle !== 'none' && Number.parseFloat(style.outlineWidth) >= 2,
    };
  });
}

/**
 * The element Tab moved focus to shows the focus ring. Focus that has left the document (the
 * browser's own interface after the last element) has no element to check, nor has a result the
 * page focused programmatically while Tab was pressed.
 */
export async function expectVisibleFocus(page: Page): Promise<void> {
  const state = await focusState(page);
  if (state !== null) {
    expect(state.ring, `a visible focus ring on ${state.description}`).toBe(true);
  }
}

/**
 * Whether `target` comes before the focused element in the document, so Shift+Tab reaches it
 * without wrapping. Playwright 1.65.2's Firefox does not wrap: past the last element focus leaves
 * the document and further presses do not bring it back.
 */
async function precedesFocus(target: Locator): Promise<boolean> {
  return target.evaluate((node) => {
    const active = document.activeElement;
    if (active === null || active === document.body || active === document.documentElement || node.contains(active)) {
      return false;
    }
    return (node.compareDocumentPosition(active) & Node.DOCUMENT_POSITION_FOLLOWING) !== 0;
  });
}

/**
 * Presses Tab, or Shift+Tab when the target comes before the focused element, until `target` has
 * focus, checking the focus ring at every stop on the way; returns the number of presses. The
 * target must be visible first: a streamed segment (a route's `loading.tsx` fallback, then its
 * content) is revealed only once input pauses, so tabbing at once would cycle through the shell
 * around the fallback. The target is resolved again before every press, since an action's answer
 * or a soft navigation may render it anew.
 */
export async function tabTo(page: Page, target: Locator, options: { readonly backwards?: boolean } = {}): Promise<number> {
  await expect(target).toBeVisible({ timeout: 15_000 });
  const backwards = options.backwards ?? (await precedesFocus(target));
  for (let presses = 0; presses <= MAX_TAB_STOPS; presses += 1) {
    if (await target.evaluate((node) => node === document.activeElement, undefined, { timeout: 15_000 })) {
      return presses;
    }
    await page.keyboard.press(backwards ? 'Shift+Tab' : 'Tab');
    await expectVisibleFocus(page);
  }
  throw new Error(`Tab did not reach the target within ${MAX_TAB_STOPS} presses`);
}

/**
 * `target` has focus and shows the focus ring although the page, not Tab, moved focus there (a
 * dialog's Cancel, a form's first field after its disclosure opened; F.9 review A9). Results the
 * page focuses (`tabindex="-1"` status messages) are not controls and carry no ring by design.
 */
export async function expectFocusRing(target: Locator): Promise<void> {
  await expect(target).toBeFocused();
  const ring = await target.evaluate((element) => {
    const style = getComputedStyle(element);
    return style.outlineStyle !== 'none' && Number.parseFloat(style.outlineWidth) >= 2;
  });
  expect(ring, 'a visible focus ring on the programmatically focused control').toBe(true);
}

/** Tabs to a text field and types `text` into it, replacing what it held. */
export async function typeInto(page: Page, field: Locator, text: string): Promise<void> {
  await tabTo(page, field);
  await page.keyboard.press('ControlOrMeta+A');
  await page.keyboard.press('Delete');
  await page.keyboard.type(text);
  await expect(field).toHaveValue(text);
}

/** Tabs to a native select and chooses an option by typing its label (type-ahead; the list stays closed). */
export async function chooseByTyping(page: Page, select: Locator, label: string, value: string): Promise<void> {
  await tabTo(page, select);
  await page.keyboard.type(label);
  await expect(select).toHaveValue(value);
}

/** Tabs to a control and presses Enter on it. */
export async function activate(page: Page, control: Locator, key: 'Enter' | 'Space' = 'Enter'): Promise<void> {
  await tabTo(page, control);
  await page.keyboard.press(key);
}
