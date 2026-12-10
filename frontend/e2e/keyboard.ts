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
    if (element === null || element === document.body || element === document.documentElement) {
      return null;
    }
    const style = getComputedStyle(element);
    const name = (element.getAttribute('aria-label') ?? element.textContent ?? '').replace(/\s+/g, ' ').trim().slice(0, 60);
    return {
      description: `${element.tagName.toLowerCase()}${element.id === '' ? '' : `#${element.id}`} "${name}"`,
      ring: element.matches(':focus-visible') && style.outlineStyle !== 'none' && Number.parseFloat(style.outlineWidth) >= 2,
    };
  });
}

/**
 * The element Tab moved focus to shows the focus ring. Focus that has left the document (the
 * browser's own interface after the last element) has no element to check.
 */
export async function expectVisibleFocus(page: Page): Promise<void> {
  const state = await focusState(page);
  if (state !== null) {
    expect(state.ring, `a visible focus ring on ${state.description}`).toBe(true);
  }
}

/**
 * Presses Tab (or Shift+Tab) until `target` has focus, checking the focus ring at every stop on the
 * way; returns the number of presses.
 */
export async function tabTo(page: Page, target: Locator, options: { readonly backwards?: boolean } = {}): Promise<number> {
  const element = await target.elementHandle({ timeout: 15_000 });
  if (element === null) {
    throw new Error('the target of the Tab journey is not on the page');
  }
  try {
    for (let presses = 0; presses <= MAX_TAB_STOPS; presses += 1) {
      if (await element.evaluate((node) => node === document.activeElement)) {
        return presses;
      }
      await page.keyboard.press(options.backwards === true ? 'Shift+Tab' : 'Tab');
      await expectVisibleFocus(page);
    }
  } finally {
    await element.dispose();
  }
  throw new Error(`Tab did not reach the target within ${MAX_TAB_STOPS} presses`);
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
