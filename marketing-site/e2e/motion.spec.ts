// The page-level motion controller (authorisation sections 9 and 10, plan 8.3, A11Y-4): one
// "Pause animations" control, its precedence over the hero's own controls, hidden tabs and scrolling,
// reduced motion at runtime (also during the hero's rewind), the static Figure 1 of /how-it-works/
// and the pages without JavaScript.
//
// No fixed sleeps (AGENTS.md 12.1): where a test must show that nothing starts, it records every
// state the hero takes and lets the page settle for a few animation frames after the last action
// (the hero decides synchronously in its event handlers and observer callbacks).
import { expect, test, type Page } from '@playwright/test';

const WIDE = { width: 1440, height: 900 };
const PHONE = { width: 390, height: 844 };
const hero = (page: Page) => page.locator('hero-lifecycle');
const pageControl = (page: Page) => page.locator('.header__motion button');

interface Recorder {
  heroStates?: string[];
  /** The hero's data-state and data-phase changes, in order. */
  heroChanges?: string[];
}

async function heroState(page: Page): Promise<string | undefined> {
  return hero(page).evaluate((element) => (element as HTMLElement).dataset.state);
}

async function waitForState(page: Page, state: string, timeout = 30_000): Promise<void> {
  await expect.poll(() => heroState(page), { timeout }).toBe(state);
}

/**
 * Lets observers and animation-frame work run for `frames` animation frames. The default covers a
 * decision made in an event handler or an observer callback; AUTOPLAY_FRAMES covers the whole road
 * to an autoplay (the hero's 30-frame smoothness probe and its 360 ms rewind).
 */
async function settle(page: Page, frames = 3): Promise<void> {
  await page.evaluate((count) => new Promise<void>((resolve) => {
    let left = count;
    const frame = () => (--left <= 0 ? resolve() : requestAnimationFrame(frame));
    requestAnimationFrame(frame);
  }), frames);
}

const AUTOPLAY_FRAMES = 90;

/** From now on, records every data-state the hero takes, and the order of its state and phase changes. */
async function recordHeroStates(page: Page): Promise<void> {
  await hero(page).evaluate((element) => {
    const recorder = window as unknown as Recorder;
    recorder.heroStates = [];
    recorder.heroChanges = [];
    new MutationObserver((records) => {
      for (const record of records) {
        recorder.heroChanges!.push(record.attributeName!);
        if (record.attributeName === 'data-state') recorder.heroStates!.push((element as HTMLElement).dataset.state ?? '');
      }
    }).observe(element, { attributes: true, attributeFilter: ['data-state', 'data-phase'] });
  });
}

/** Whether the hero came to rest while its rewind was still running (its state changed before the rewind's phase ended). */
async function restedDuringTheRewind(page: Page): Promise<boolean> {
  const changes = await page.evaluate(() => (window as unknown as Recorder).heroChanges ?? []);
  const state = changes.indexOf('data-state');
  const phase = changes.indexOf('data-phase');
  return state >= 0 && phase >= 0 && state < phase;
}

async function recordedHeroStates(page: Page): Promise<string[]> {
  return page.evaluate(() => (window as unknown as Recorder).heroStates ?? []);
}

/** Script animations and CSS animations that run now (not hover or focus transitions). */
async function animating(page: Page): Promise<number> {
  return page.evaluate(() => document.getAnimations().filter((animation) => !(animation instanceof CSSTransition) && animation.playState === 'running').length);
}

async function setVisibility(page: Page, state: 'hidden' | 'visible'): Promise<void> {
  await page.evaluate((value) => {
    Object.defineProperty(document, 'visibilityState', { configurable: true, get: () => value });
    document.dispatchEvent(new Event('visibilitychange'));
  }, state);
}

/** Scrolls the figure off screen (asserted), then back into view. */
async function scrollAwayAndBack(page: Page): Promise<void> {
  await page.evaluate(() => window.scrollTo(0, document.body.scrollHeight / 2));
  await expect.poll(() => hero(page).locator('.instrument__stage').evaluate((element) => element.getBoundingClientRect().bottom < 0)).toBe(true);
  await settle(page);
  await hero(page).locator('.instrument__stage').scrollIntoViewIfNeeded();
  await settle(page);
}

async function waitForRewind(page: Page): Promise<void> {
  await expect.poll(() => hero(page).evaluate((element) => (element as HTMLElement).dataset.phase ?? ''), { timeout: 10_000, intervals: [10] }).toBe('rewind');
}

async function waitForRewindEnd(page: Page): Promise<void> {
  await expect.poll(() => hero(page).evaluate((element) => (element as HTMLElement).dataset.phase ?? '')).toBe('');
  await settle(page);
}

test.describe('page-level motion control', () => {
  test.use({ viewport: WIDE });
  test.beforeEach(async ({ page }) => {
    await page.addInitScript(() => Object.defineProperty(navigator, 'hardwareConcurrency', { configurable: true, get: () => 8 }));
  });

  test('givenPageLevelPause_whenActivated_thenNoElementAnimates', async ({ page }) => {
    await page.goto('/');
    await waitForState(page, 'playing', 10_000);
    expect(await animating(page)).toBeGreaterThan(0);
    await pageControl(page).click();
    await expect(pageControl(page)).toHaveAttribute('aria-pressed', 'true');
    await expect(pageControl(page)).toHaveAccessibleName('Pause animations');
    expect(await animating(page)).toBe(0);
    await recordHeroStates(page);
    await scrollAwayAndBack(page);
    await setVisibility(page, 'hidden');
    await setVisibility(page, 'visible');
    await settle(page);
    expect(await animating(page)).toBe(0);
    expect(await heroState(page)).toBe('paused');
    expect(await recordedHeroStates(page)).not.toContain('playing');
  });

  test('givenPageLevelPause_whenACssAnimationRuns_thenItIsPausedUntilReleased', async ({ page }) => {
    // Nonessential CSS emphasis follows the controller through html[data-motion-paused].
    await page.goto('/');
    // Through the CSSOM, which the page's CSP (style-src 'self') allows, unlike an inline style.
    await page.evaluate(() => {
      const sheet = [...document.styleSheets].find((candidate) => candidate.href !== null)!;
      sheet.insertRule('@keyframes motion-probe { to { opacity: 0.5; } }', sheet.cssRules.length);
      const probe = document.createElement('div');
      probe.id = 'probe';
      probe.style.animation = 'motion-probe 1s linear infinite';
      document.body.append(probe);
    });
    const playState = () => page.evaluate(() => document.getElementById('probe')!.getAnimations()[0]!.playState);
    expect(await playState()).toBe('running');
    await pageControl(page).click();
    expect(await playState()).toBe('paused');
    await pageControl(page).click();
    expect(await playState()).toBe('running');
  });

  test('givenPageLevelPause_whenActivated_thenTheSharedDurationTokensAreZero', async ({ page }) => {
    // Transitions built on the duration tokens (decision 201: the signature lab's verdict) stop moving.
    await page.goto('/');
    // In milliseconds, whichever unit the built CSS spells it with.
    const duration = () => page.evaluate(() => {
      const value = getComputedStyle(document.documentElement).getPropertyValue('--hr-duration-base').trim();
      return Number.parseFloat(value) * (value.endsWith('ms') ? 1 : 1000);
    });
    expect(await duration()).toBe(200);
    await pageControl(page).click();
    expect(await duration()).toBe(0);
    await pageControl(page).click();
    expect(await duration()).toBe(200);
  });

  test('givenPageLevelPause_whenReleased_thenTheHeroItStoppedResumes', async ({ page }) => {
    await page.goto('/');
    await waitForState(page, 'playing', 10_000);
    await pageControl(page).click();
    await waitForState(page, 'paused');
    await pageControl(page).click();
    await expect(pageControl(page)).toHaveAttribute('aria-pressed', 'false');
    await waitForState(page, 'playing');
  });

  test('givenHeroPausedByItsOwnControl_whenPageLevelPauseIsReleased_thenTheHeroStaysPaused', async ({ page }) => {
    await page.goto('/');
    await waitForState(page, 'playing', 10_000);
    await hero(page).locator('[data-action="toggle"]').click();
    await waitForState(page, 'paused');
    await recordHeroStates(page);
    await pageControl(page).click();
    await pageControl(page).click();
    await settle(page);
    expect(await heroState(page)).toBe('paused');
    expect(await recordedHeroStates(page)).not.toContain('playing');
    await expect(hero(page).locator('[data-action="toggle"]')).toHaveAttribute('aria-pressed', 'true');
  });

  test('givenPageLevelPause_whenTheHerosOwnPlayIsPressed_thenThatFigurePlaysAndThePagePauseStays', async ({ page }) => {
    await page.goto('/');
    await waitForState(page, 'playing', 10_000);
    await pageControl(page).click();
    await waitForState(page, 'paused');
    // An explicit request for one figure is honoured; the page-level choice stays.
    await hero(page).locator('[data-action="toggle"]').click();
    await waitForState(page, 'playing');
    await expect(pageControl(page)).toHaveAttribute('aria-pressed', 'true');
    // Pausing the page again stops it.
    await pageControl(page).click();
    await pageControl(page).click();
    await waitForState(page, 'paused');
  });

  test('givenExplicitPlayUnderPagePause_whenScrolledAwayAndBack_thenTheFigureResumes', async ({ page }) => {
    await page.goto('/');
    await waitForState(page, 'playing', 10_000);
    await pageControl(page).click();
    await hero(page).locator('[data-action="toggle"]').click();
    await waitForState(page, 'playing');
    await page.evaluate(() => window.scrollTo(0, document.body.scrollHeight / 2));
    await waitForState(page, 'paused');
    await hero(page).locator('.instrument__stage').scrollIntoViewIfNeeded();
    await waitForState(page, 'playing');
  });

  test('givenExplicitPlayUnderPagePause_whenTabHiddenAndVisible_thenTheFigureResumes', async ({ page }) => {
    await page.goto('/');
    await waitForState(page, 'playing', 10_000);
    await pageControl(page).click();
    await hero(page).locator('[data-action="toggle"]').click();
    await waitForState(page, 'playing');
    await setVisibility(page, 'hidden');
    expect(await heroState(page)).toBe('paused');
    await setVisibility(page, 'visible');
    expect(await heroState(page)).toBe('playing');
  });

  test('givenReducedMotionAndExplicitPlay_whenTabHiddenAndVisible_thenTheFigureResumes', async ({ page }) => {
    // Under reduced motion nothing autoplays, but the visitor's own Play still plays (in steps
    // without tweening), and a hidden tab pauses and resumes it like any other playback.
    await page.emulateMedia({ reducedMotion: 'reduce' });
    await page.goto('/');
    await waitForState(page, 'rest');
    await hero(page).locator('[data-action="toggle"]').click();
    await waitForState(page, 'playing');
    await setVisibility(page, 'hidden');
    expect(await heroState(page)).toBe('paused');
    await setVisibility(page, 'visible');
    expect(await heroState(page)).toBe('playing');
  });

  test('givenReducedMotionAndExplicitPlay_whenThePagePauseIsSetAndReleased_thenTheFigureResumes', async ({ page }) => {
    await page.emulateMedia({ reducedMotion: 'reduce' });
    await page.goto('/');
    await waitForState(page, 'rest');
    await hero(page).locator('[data-action="toggle"]').click();
    await waitForState(page, 'playing');
    await pageControl(page).click();
    expect(await heroState(page)).toBe('paused');
    await pageControl(page).click();
    expect(await heroState(page)).toBe('playing');
  });

  // A guard rather than a red test: it passes before and after the review fixes.
  test('givenExplicitPlayUnderPagePauseInterruptedByAHiddenTab_whenThePagePauseIsReleased_thenTheFigurePlays', async ({ page }) => {
    await page.goto('/');
    await waitForState(page, 'playing', 10_000);
    await pageControl(page).click();
    await hero(page).locator('[data-action="toggle"]').click();
    await waitForState(page, 'playing');
    await setVisibility(page, 'hidden');
    await page.evaluate(() => (document.querySelector('.header__motion button') as HTMLButtonElement).click());
    expect(await heroState(page)).toBe('paused');
    await setVisibility(page, 'visible');
    expect(await heroState(page)).toBe('playing');
  });

  test('givenPagePauseBeforeTheAutoplay_whenReleasedAndScrolledBack_thenNoAutoplay', async ({ page }) => {
    // A page-level pause that suppressed the one autoplay uses it up: the figure stays at its rest
    // frame and the visitor uses Play.
    // The page is scrolled far below the figure when parsing ends, before its scripts run, so the
    // figure has not autoplayed yet (asserted).
    await page.addInitScript(() => {
      const bottom = () => window.scrollTo(0, document.documentElement.scrollHeight);
      document.addEventListener('readystatechange', () => {
        if (document.readyState === 'interactive') bottom();
      });
      document.addEventListener('DOMContentLoaded', bottom);
    });
    await page.goto('/');
    await expect(hero(page).locator('.instrument__stage')).not.toBeInViewport();
    await settle(page);
    expect(await heroState(page)).toBe('rest');
    expect(await hero(page).evaluate((element) => (element as HTMLElement).dataset.phase ?? '')).toBe('');
    await expect(hero(page)).not.toHaveAttribute('data-autoplay', /.*/);
    await page.evaluate(() => (document.querySelector('.header__motion button') as HTMLButtonElement).click());
    await recordHeroStates(page);
    await hero(page).locator('.instrument__stage').scrollIntoViewIfNeeded();
    // The figure came into view under the pause, and the pause used the autoplay up.
    await expect(hero(page)).toHaveAttribute('data-autoplay', 'used');
    await pageControl(page).click();
    await expect(pageControl(page)).toHaveAttribute('aria-pressed', 'false');
    await scrollAwayAndBack(page);
    await settle(page, AUTOPLAY_FRAMES);
    expect(await heroState(page)).toBe('rest');
    expect(await recordedHeroStates(page)).not.toContain('playing');
    expect(await page.evaluate(() => document.querySelector<HTMLElement>('hero-lifecycle')!.dataset.phase ?? '')).toBe('');
  });

  test('givenUserPause_whenTabHiddenAndVisibleAgain_thenTheHeroStaysPaused', async ({ page }) => {
    await page.goto('/');
    await waitForState(page, 'playing', 10_000);
    await hero(page).locator('[data-action="toggle"]').click();
    await setVisibility(page, 'hidden');
    await setVisibility(page, 'visible');
    await settle(page);
    expect(await heroState(page)).toBe('paused');
  });

  test('givenUserPause_whenScrolledAwayAndBack_thenTheHeroStaysPaused', async ({ page }) => {
    await page.goto('/');
    await waitForState(page, 'playing', 10_000);
    await hero(page).locator('[data-action="toggle"]').click();
    await recordHeroStates(page);
    await scrollAwayAndBack(page);
    expect(await heroState(page)).toBe('paused');
    expect(await recordedHeroStates(page)).not.toContain('playing');
  });

  test('givenPageLevelPause_whenTabHiddenAndVisibleAgain_thenNothingResumes', async ({ page }) => {
    await page.goto('/');
    await waitForState(page, 'playing', 10_000);
    await pageControl(page).click();
    await setVisibility(page, 'hidden');
    await setVisibility(page, 'visible');
    await settle(page);
    expect(await heroState(page)).toBe('paused');
    expect(await animating(page)).toBe(0);
  });

  test('givenHiddenTabWhilePlaying_whenPageLevelPauseIsSetAndTheTabReturns_thenStillPaused', async ({ page }) => {
    await page.goto('/');
    await waitForState(page, 'playing', 10_000);
    await setVisibility(page, 'hidden');
    await waitForState(page, 'paused');
    await page.evaluate(() => (document.querySelector('.header__motion button') as HTMLButtonElement).click());
    await setVisibility(page, 'visible');
    await settle(page);
    expect(await heroState(page)).toBe('paused');
    // Releasing the page-level pause resumes what was stopped for the hidden tab.
    await pageControl(page).click();
    await waitForState(page, 'playing');
  });

  test('givenReducedMotionDuringTheRewind_whenItTurnsOn_thenTheRestFrameAndNoPlayback', async ({ page }) => {
    // Authorisation section 9: reduced motion switched on during the rewind fade itself (asserted:
    // the figure rests before the rewind's phase ends).
    await page.goto('/');
    await waitForRewind(page);
    await recordHeroStates(page);
    await page.emulateMedia({ reducedMotion: 'reduce' });
    await waitForState(page, 'rest');
    await waitForRewindEnd(page);
    expect(await restedDuringTheRewind(page)).toBe(true);
    expect(await heroState(page)).toBe('rest');
    expect(await recordedHeroStates(page)).not.toContain('playing');
    expect(await animating(page)).toBe(0);
    // Nothing is left faded: the rest frame is the static markup.
    expect(Number(await hero(page).locator('.fig--wide [data-k="c-final"]').evaluate((element) => getComputedStyle(element).opacity))).toBe(1);
    await expect(hero(page).locator('[data-transcript]')).toHaveAttribute('open', '');
  });

  test('givenPageLevelPauseDuringTheRewind_whenSet_thenNoPlaybackStarts', async ({ page }) => {
    await page.goto('/');
    await waitForRewind(page);
    await recordHeroStates(page);
    const phaseAtClick = await page.evaluate(() => {
      const phase = document.querySelector<HTMLElement>('hero-lifecycle')!.dataset.phase ?? 'none';
      (document.querySelector('.header__motion button') as HTMLButtonElement).click();
      return phase;
    });
    expect(phaseAtClick).toBe('rewind');
    await waitForRewindEnd(page);
    expect(await heroState(page)).toBe('rest');
    expect(await recordedHeroStates(page)).not.toContain('playing');
    expect(await animating(page)).toBe(0);
  });

  test('givenKeyboard_whenThePageLevelControlIsUsed_thenItTogglesWithSpaceAndEnter', async ({ page }) => {
    await page.goto('/');
    await pageControl(page).focus();
    await page.keyboard.press('Space');
    await expect(pageControl(page)).toHaveAttribute('aria-pressed', 'true');
    await page.keyboard.press('Enter');
    await expect(pageControl(page)).toHaveAttribute('aria-pressed', 'false');
  });

  test('givenPageLevelPause_whenPressed_thenTheControlShowsItWithMoreThanColourAndHasNoTitle', async ({ page }) => {
    await page.goto('/');
    const control = pageControl(page);
    await expect(control).not.toHaveAttribute('title', /.*/);
    await expect(control.locator('.motion__pause')).toBeVisible();
    await expect(control.locator('.motion__play')).toBeHidden();
    await control.click();
    await expect(control.locator('.motion__pause')).toBeHidden();
    await expect(control.locator('.motion__play')).toBeVisible();
  });

  test('givenHeroRemoved_whenDisconnected_thenNoAnimationRemains', async ({ page }) => {
    await page.goto('/');
    await waitForState(page, 'playing', 10_000);
    await page.evaluate(() => document.querySelector('hero-lifecycle')!.remove());
    expect(await page.evaluate(() => document.getAnimations().filter((animation) => !(animation instanceof CSSTransition)).length)).toBe(0);
  });

  test('givenHeroRemovedDuringTheRewind_whenTheRewindEnds_thenTheDetachedFigureIsNotPlaying', async ({ page }) => {
    await page.goto('/');
    await waitForRewind(page);
    const detached = await page.evaluateHandle(() => {
      const element = document.querySelector<HTMLElement>('hero-lifecycle')!;
      // Removed during the rewind itself (asserted in the same task).
      if (element.dataset.phase !== 'rewind') throw new Error('the rewind ended before the removal');
      element.remove();
      return element;
    });
    await expect.poll(() => detached.evaluate((element) => element.dataset.phase ?? '')).toBe('');
    await page.evaluate(() => new Promise<void>((resolve) => requestAnimationFrame(() => requestAnimationFrame(() => resolve()))));
    expect(await detached.evaluate((element) => element.dataset.state)).not.toBe('playing');
    expect(await page.evaluate(() => document.getAnimations().filter((animation) => !(animation instanceof CSSTransition)).length)).toBe(0);
  });

  test('givenHeroReattached_whenItsToggleIsPressed_thenItTogglesOnce', async ({ page }) => {
    await page.goto('/');
    await waitForState(page, 'playing', 10_000);
    await page.evaluate(() => {
      const element = document.querySelector('hero-lifecycle')!;
      const parent = element.parentElement!;
      element.remove();
      parent.append(element);
    });
    await hero(page).locator('[data-action="toggle"]').click();
    expect(['playing', 'paused']).toContain(await heroState(page));
    const before = await heroState(page);
    await hero(page).locator('[data-action="toggle"]').click();
    expect(await heroState(page)).not.toBe(before);
  });

  test('givenPageControlReattached_whenPressed_thenItTogglesOnce', async ({ page }) => {
    await page.goto('/');
    await page.evaluate(() => {
      const element = document.querySelector('.header__motion motion-control')!;
      const parent = element.parentElement!;
      element.remove();
      parent.append(element);
    });
    await pageControl(page).click();
    await expect(pageControl(page)).toHaveAttribute('aria-pressed', 'true');
    await pageControl(page).click();
    await expect(pageControl(page)).toHaveAttribute('aria-pressed', 'false');
  });
});

test.describe('page-level motion control on a phone', () => {
  test.use({ viewport: PHONE, isMobile: true, hasTouch: true });
  test.beforeEach(async ({ page }) => {
    await page.addInitScript(() => Object.defineProperty(navigator, 'hardwareConcurrency', { configurable: true, get: () => 8 }));
  });

  test('givenNoPagePauseOnAPhone_whenTheFigureComesIntoView_thenItPlays', async ({ page }) => {
    // The positive control of the next test.
    await page.goto('/');
    await hero(page).locator('.fig--narrow').evaluate((element) => element.scrollIntoView({ block: 'start' }));
    await waitForState(page, 'playing', 10_000);
  });

  test('givenPageLevelPauseFromTheMenu_whenTheFigureComesIntoView_thenNoAutoplay', async ({ page }) => {
    await page.goto('/');
    await page.getByRole('button', { name: 'Menu' }).click();
    const menuControl = page.locator('#site-menu motion-control button');
    await expect(menuControl).toBeVisible();
    await menuControl.click();
    await expect(menuControl).toHaveAttribute('aria-pressed', 'true');
    // The header's instance shows the same state.
    await expect(pageControl(page)).toHaveAttribute('aria-pressed', 'true');
    await page.keyboard.press('Escape');
    await recordHeroStates(page);
    await hero(page).locator('.fig--narrow').evaluate((element) => element.scrollIntoView({ block: 'start' }));
    await settle(page, AUTOPLAY_FRAMES);
    expect(await heroState(page)).toBe('rest');
    expect(await recordedHeroStates(page)).not.toContain('playing');
    expect(await hero(page).evaluate((element) => (element as HTMLElement).dataset.phase ?? '')).toBe('');
  });
});

test.describe('pages without motion', () => {
  test('givenHowItWorks_whenLoaded_thenFigureOneIsStaticWithoutControlsOrScript', async ({ page }) => {
    const scripts: string[] = [];
    page.on('request', (request) => {
      if (request.resourceType() === 'script') scripts.push(new URL(request.url()).pathname);
    });
    await page.goto('/how-it-works/', { waitUntil: 'networkidle' });
    await expect(page.locator('hero-lifecycle')).toHaveCount(0);
    await expect(page.locator('[data-player]')).toHaveCount(0);
    await expect(page.locator('motion-control')).toHaveCount(0);
    expect(scripts.filter((path) => /HeroScript|hero-lifecycle|motion/.test(path))).toEqual([]);
    expect(await page.evaluate(() => document.getAnimations().length)).toBe(0);
    await expect(page.locator('.instrument [data-transcript-step]')).toHaveCount(6);
    await expect(page.getByText('Show technical details')).toBeVisible();
    await expect(page.getByText('The animation compresses time', { exact: false })).toHaveCount(0);
    await expect(page.locator('.fig--wide').getByText('Delivered, cycle 1', { exact: true })).toBeVisible();
  });

  test('givenPageWithoutAnimation_whenLoaded_thenNoPauseAnimationsControl', async ({ page }) => {
    await page.goto('/faq/');
    await expect(page.locator('motion-control')).toHaveCount(0);
  });
});

test.describe('without JavaScript', () => {
  test.use({ javaScriptEnabled: false, viewport: WIDE });

  test('givenNoJavaScript_whenStoryPageLoads_thenEveryChapterFigureAndTextVisible', async ({ page }) => {
    await page.goto('/how-it-works/');
    const chapters = page.locator('.hiw__chapter');
    expect(await chapters.count()).toBeGreaterThan(3);
    for (const chapter of await chapters.all()) {
      await expect(chapter.locator('h2')).toBeVisible();
      for (const paragraph of await chapter.locator('p, li').all()) await expect(paragraph).toBeVisible();
      for (const figure of await chapter.locator('figure').all()) await expect(figure).toBeVisible();
    }
    await expect(page.locator('.instrument .fig--wide')).toBeVisible();
    await expect(page.locator('.instrument [data-transcript-step]')).toHaveCount(6);
  });

  test('givenNoJavaScript_whenHomeLoads_thenThePageLevelControlIsNotReachable', async ({ page }) => {
    await page.goto('/');
    await expect(pageControl(page)).toBeHidden();
  });

  test('givenNoJavaScript_whenMenuOpenedOnPhone_thenNoAnimationsLabelWithoutItsControl', async ({ page }) => {
    await page.setViewportSize(PHONE);
    await page.goto('/');
    await page.getByRole('button', { name: 'Menu' }).click();
    await expect(page.locator('#site-menu')).toBeVisible();
    await expect(page.locator('#site-menu .menu__motion')).toBeHidden();
  });
});
