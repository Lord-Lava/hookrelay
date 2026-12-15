// The page-level motion controller (authorisation sections 9 and 10, plan 8.3, A11Y-4): one
// "Pause animations" control, its precedence over the hero's own controls, hidden tabs and scrolling,
// reduced motion at runtime (also during the hero's rewind), the static Figure 1 of /how-it-works/
// and the pages without JavaScript.
import { expect, test, type Page } from '@playwright/test';

const WIDE = { width: 1440, height: 900 };
const PHONE = { width: 390, height: 844 };
const hero = (page: Page) => page.locator('hero-lifecycle');
const pageControl = (page: Page) => page.locator('.header__motion button');

async function heroState(page: Page): Promise<string | undefined> {
  return hero(page).evaluate((element) => (element as HTMLElement).dataset.state);
}

async function waitForState(page: Page, state: string, timeout = 30_000): Promise<void> {
  await expect.poll(() => heroState(page), { timeout }).toBe(state);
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
    await page.waitForTimeout(1200);
    expect(await animating(page)).toBe(0);
    expect(await heroState(page)).toBe('paused');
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
    await pageControl(page).click();
    await pageControl(page).click();
    await page.waitForTimeout(800);
    expect(await heroState(page)).toBe('paused');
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

  test('givenUserPause_whenTabHiddenAndVisibleAgain_thenTheHeroStaysPaused', async ({ page }) => {
    await page.goto('/');
    await waitForState(page, 'playing', 10_000);
    await hero(page).locator('[data-action="toggle"]').click();
    await setVisibility(page, 'hidden');
    await setVisibility(page, 'visible');
    await page.waitForTimeout(800);
    expect(await heroState(page)).toBe('paused');
  });

  test('givenUserPause_whenScrolledAwayAndBack_thenTheHeroStaysPaused', async ({ page }) => {
    await page.goto('/');
    await waitForState(page, 'playing', 10_000);
    await hero(page).locator('[data-action="toggle"]').click();
    await page.evaluate(() => window.scrollTo(0, document.body.scrollHeight / 2));
    await page.waitForTimeout(400);
    await hero(page).scrollIntoViewIfNeeded();
    await page.waitForTimeout(800);
    expect(await heroState(page)).toBe('paused');
  });

  test('givenPageLevelPause_whenTabHiddenAndVisibleAgain_thenNothingResumes', async ({ page }) => {
    await page.goto('/');
    await waitForState(page, 'playing', 10_000);
    await pageControl(page).click();
    await setVisibility(page, 'hidden');
    await setVisibility(page, 'visible');
    await page.waitForTimeout(800);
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
    await page.waitForTimeout(800);
    expect(await heroState(page)).toBe('paused');
    // Releasing the page-level pause resumes what was stopped for the hidden tab.
    await pageControl(page).click();
    await waitForState(page, 'playing');
  });

  test('givenReducedMotionDuringTheRewind_whenItTurnsOn_thenTheRestFrameAndNoPlayback', async ({ page }) => {
    // Authorisation section 9: reduced motion switched on during the rewind fade itself.
    await page.goto('/');
    await expect.poll(() => hero(page).evaluate((element) => (element as HTMLElement).dataset.phase ?? ''), { timeout: 10_000, intervals: [10] }).toBe('rewind');
    await page.emulateMedia({ reducedMotion: 'reduce' });
    await waitForState(page, 'rest');
    await page.waitForTimeout(1500);
    expect(await heroState(page)).toBe('rest');
    expect(await animating(page)).toBe(0);
    // Nothing is left faded: the rest frame is the static markup.
    expect(Number(await hero(page).locator('.fig--wide [data-k="c-final"]').evaluate((element) => getComputedStyle(element).opacity))).toBe(1);
    await expect(hero(page).locator('[data-transcript]')).toHaveAttribute('open', '');
  });

  test('givenPageLevelPauseDuringTheRewind_whenSet_thenNoPlaybackStarts', async ({ page }) => {
    await page.goto('/');
    await expect.poll(() => hero(page).evaluate((element) => (element as HTMLElement).dataset.phase ?? ''), { timeout: 10_000, intervals: [10] }).toBe('rewind');
    await page.evaluate(() => (document.querySelector('.header__motion button') as HTMLButtonElement).click());
    await page.waitForTimeout(1200);
    expect(await heroState(page)).toBe('rest');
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

  test('givenHeroRemoved_whenDisconnected_thenNoAnimationRemains', async ({ page }) => {
    await page.goto('/');
    await waitForState(page, 'playing', 10_000);
    await page.evaluate(() => document.querySelector('hero-lifecycle')!.remove());
    expect(await page.evaluate(() => document.getAnimations().filter((animation) => !(animation instanceof CSSTransition)).length)).toBe(0);
  });
});

test.describe('page-level motion control on a phone', () => {
  test.use({ viewport: PHONE, isMobile: true, hasTouch: true });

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
    await hero(page).locator('.fig--narrow').evaluate((element) => element.scrollIntoView({ block: 'start' }));
    await page.waitForTimeout(2500);
    expect(await heroState(page)).toBe('rest');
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
