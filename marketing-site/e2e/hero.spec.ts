// The animated hero (Figure 1; plan 8.2 to 8.4 and 8.7; A11Y-2, A11Y-4, A11Y-7; PERF-2, PERF-3):
// autoplay only when motion is welcome and the figure is on screen, the Pause control first, a
// silent status region during autoplay, steps by keyboard with announcements, pause off screen and
// in a hidden tab, reduced motion and no JavaScript showing the final frame and the transcript, no
// layout shift, axe clean during and after the animation in both themes.
import AxeBuilder from '@axe-core/playwright';
import { expect, test, type Page } from '@playwright/test';
import { fixAutoplayGate } from './autoplay.ts';

const AXE_TAGS = ['wcag2a', 'wcag2aa', 'wcag21a', 'wcag21aa', 'wcag22aa'];
const WIDE = { width: 1440, height: 900 };
const PHONE = { width: 390, height: 844 };
const hero = (page: Page) => page.locator('hero-lifecycle');

async function heroState(page: Page): Promise<string | undefined> {
  return hero(page).evaluate((element) => (element as HTMLElement).dataset.state);
}

async function waitForState(page: Page, state: string, timeout = 30_000): Promise<void> {
  await expect.poll(() => heroState(page), { timeout }).toBe(state);
}

/** Script animations (not CSS transitions of hover or focus) that are running now. */
async function running(page: Page): Promise<number> {
  return page.evaluate(() => document.getAnimations()
    .filter((animation) => !(animation instanceof CSSTransition) && !(animation instanceof CSSAnimation) && animation.playState === 'running').length);
}

/** The current times of the script animations. */
async function scriptTimes(page: Page): Promise<(CSSNumberish | null)[]> {
  return page.evaluate(() => document.getAnimations()
    .filter((animation) => !(animation instanceof CSSTransition) && !(animation instanceof CSSAnimation)).map((animation) => animation.currentTime));
}

test.describe('hero with motion', () => {
  test.use({ viewport: WIDE });
  // Review L6: the autoplay gate reads the core count and the frame rate; fix both so the runner's own do not close it.
  test.beforeEach(async ({ page }) => {
    await fixAutoplayGate(page);
  });

  test('givenMotionWelcome_whenFigureInView_thenAutoplaysOnceAndRestsAtTheStaticFrame', async ({ page }) => {
    await page.goto('/');
    await waitForState(page, 'playing');
    expect(await running(page)).toBeGreaterThan(0);
    await waitForState(page, 'rest');
    // The rest frame is the static markup: no animation and no particle remain.
    expect(await page.evaluate(() => document.getAnimations().length)).toBe(0);
    await expect(hero(page).locator('.particle')).toHaveCount(0);
    // Review L2: at rest the toggle is a plain "Play" button, not a pressed "Pause".
    const toggle = hero(page).locator('[data-action="toggle"]');
    expect(await toggle.getAttribute('aria-pressed')).toBeNull();
    await expect(toggle).toHaveAccessibleName('Play');
    // It never loops.
    await page.waitForTimeout(1500);
    expect(await heroState(page)).toBe('rest');
  });

  test('givenAutoplay_whenRunning_thenStatusRegionStaysSilent', async ({ page }) => {
    await page.goto('/');
    await hero(page).evaluate((element) => {
      const status = element.querySelector('[data-hero-status]')!;
      (window as unknown as { heroAnnouncements: string[] }).heroAnnouncements = [];
      new MutationObserver(() => (window as unknown as { heroAnnouncements: string[] }).heroAnnouncements.push(status.textContent ?? ''))
        .observe(status, { childList: true, characterData: true, subtree: true });
    });
    await waitForState(page, 'playing');
    await waitForState(page, 'rest');
    expect(await page.evaluate(() => (window as unknown as { heroAnnouncements: string[] }).heroAnnouncements)).toEqual([]);
  });

  test('givenAutoplay_whenPauseActivated_thenAnimationStopsAndFocusStays', async ({ page }) => {
    await page.goto('/');
    await waitForState(page, 'playing');
    const toggle = hero(page).locator('[data-action="toggle"]');
    await expect(toggle).toHaveAccessibleName('Pause');
    await toggle.click();
    await expect(toggle).toHaveAttribute('aria-pressed', 'true');
    await expect(toggle).toHaveAccessibleName('Pause');
    await expect(toggle).toBeFocused();
    expect(await running(page)).toBe(0);
    const before = await scriptTimes(page);
    await page.waitForTimeout(700);
    expect(await scriptTimes(page)).toEqual(before);
    await toggle.click();
    await expect(toggle).toHaveAttribute('aria-pressed', 'false');
    expect(await running(page)).toBeGreaterThan(0);
  });

  test('givenFigure_whenTabbingIntoIt_thenPauseIsTheFirstControl', async ({ page }) => {
    await page.goto('/');
    const first = await hero(page).evaluate((element) => {
      const focusable = element.querySelector<HTMLElement>('button, a[href], input, summary, [tabindex]:not([tabindex="-1"])');
      return focusable?.dataset.action ?? focusable?.tagName;
    });
    expect(first).toBe('toggle');
  });

  test('givenKeyboardOnly_whenSteppingThroughTheFigure_thenEachStepIsAnnouncedAndMarked', async ({ page, browserName }) => {
    test.skip(browserName === 'webkit', 'WebKit does not move focus to buttons with Tab by default');
    await page.goto('/');
    await waitForState(page, 'playing');
    await hero(page).locator('[data-action="toggle"]').focus();
    await page.keyboard.press('Space');
    await waitForState(page, 'paused');
    await page.keyboard.press('Tab');
    await expect(hero(page).locator('[data-action="previous"]')).toBeFocused();
    await page.keyboard.press('Tab');
    await expect(hero(page).locator('[data-action="next"]')).toBeFocused();
    const status = hero(page).locator('[data-hero-status]');
    const steps = hero(page).locator('[data-transcript-step]');
    for (let pressed = 0; pressed < 8; pressed += 1) {
      if ((await hero(page).locator('[data-action="next"]').getAttribute('aria-disabled')) === 'true') break;
      await page.keyboard.press('Enter');
      const current = hero(page).locator('[data-transcript-step][aria-current="step"]');
      await expect(current).toHaveCount(1);
      await expect(status).toHaveText((await current.textContent())!.replace(/\s+/g, ' ').trim());
    }
    await expect(steps.last()).toHaveAttribute('aria-current', 'step');
    await expect(hero(page).locator('[data-action="next"]')).toHaveAttribute('aria-disabled', 'true');
    await page.keyboard.press('Shift+Tab');
    await page.keyboard.press('Enter');
    await expect(steps.nth(4)).toHaveAttribute('aria-current', 'step');
    await expect(status).toHaveText((await steps.nth(4).textContent())!.replace(/\s+/g, ' ').trim());
  });

  test('givenPreviousStep_whenShown_thenTheReplayIsNotYetDrawn', async ({ page }) => {
    await page.goto('/');
    await waitForState(page, 'rest');
    await hero(page).locator('[data-action="previous"]').click();
    const replayOpacity = await hero(page).locator('.fig--wide [data-k="c-replay"]').evaluate((element) => getComputedStyle(element).opacity);
    expect(Number(replayOpacity)).toBe(0);
    const deadOpacity = await hero(page).locator('.fig--wide [data-k="c-pill"]').evaluate((element) => getComputedStyle(element).opacity);
    expect(Number(deadOpacity)).toBe(1);
  });

  test('givenPlaying_whenTabHidden_thenPausesAndResumesWhenVisibleAgain', async ({ page }) => {
    await page.goto('/');
    await waitForState(page, 'playing');
    const setVisibility = (state: string) => page.evaluate((value) => {
      Object.defineProperty(document, 'visibilityState', { configurable: true, get: () => value });
      document.dispatchEvent(new Event('visibilitychange'));
    }, state);
    await setVisibility('hidden');
    await waitForState(page, 'paused');
    expect(await running(page)).toBe(0);
    await setVisibility('visible');
    await waitForState(page, 'playing');
  });

  test('givenPlaying_whenScrolledOffScreen_thenPausesAndResumesInView', async ({ page }) => {
    await page.goto('/');
    await waitForState(page, 'playing');
    await page.evaluate(() => window.scrollTo(0, document.body.scrollHeight / 2));
    await waitForState(page, 'paused');
    await hero(page).scrollIntoViewIfNeeded();
    await waitForState(page, 'playing');
  });

  test('givenPlaying_whenReducedMotionTurnsOn_thenStopsAtTheRestFrame', async ({ page }) => {
    // Review L3.
    await page.goto('/');
    await waitForState(page, 'playing');
    await page.emulateMedia({ reducedMotion: 'reduce' });
    await waitForState(page, 'rest');
    expect(await page.evaluate(() => document.getAnimations().filter((animation) => !(animation instanceof CSSTransition)).length)).toBe(0);
    await expect(hero(page).locator('[data-transcript]')).toHaveAttribute('open', '');
  });

  test('givenFirstFrame_whenPlaying_thenTheReturnRouteAndFanOutAreFaintUntilTheirSteps', async ({ page }) => {
    // Review L5: the frame's later routes are drawn faintly and come up with their steps.
    await page.goto('/');
    await waitForState(page, 'playing');
    await hero(page).locator('[data-action="toggle"]').click();
    await hero(page).locator('[data-action="restart"]').click();
    await hero(page).locator('[data-action="toggle"]').click();
    const opacity = (key: string) => hero(page).locator(`.fig--wide [data-k="${key}"]`).first().evaluate((element) => Number(getComputedStyle(element).opacity));
    expect(await opacity('fanout-routes')).toBeLessThan(0.5);
    expect(await opacity('answer-route')).toBeLessThan(0.5);
    for (let step = 0; step < 4; step += 1) await hero(page).locator('[data-action="next"]').click();
    expect(await opacity('fanout-routes')).toBe(1);
    expect(await opacity('answer-route')).toBe(1);
  });

  test('givenTwoCores_whenLoaded_thenNoAutoplayAndTheFinalFrameStays', async ({ page }) => {
    await page.addInitScript(() => Object.defineProperty(navigator, 'hardwareConcurrency', { configurable: true, get: () => 2 }));
    await page.goto('/');
    await page.waitForTimeout(2500);
    expect(await heroState(page)).toBe('rest');
    expect(await page.evaluate(() => document.getAnimations().length)).toBe(0);
    // The visitor can still play it.
    await hero(page).locator('[data-action="restart"]').click();
    await waitForState(page, 'playing');
  });

  test('givenFramesSlowerThan50Ms_whenLoaded_thenNoAutoplayAndTheFinalFrameStays', async ({ page }) => {
    // Over the clock of beforeEach: init scripts run in the order they are added. Twice the limit, because the
    // clock stands still when two frames report one time: at 51 ms a single repeat brought the average under 50.
    await fixAutoplayGate(page, 100);
    await page.goto('/');
    // The gate let the hero measure its frames (data-autoplay), so only their rate can stop it.
    await expect(hero(page)).toHaveAttribute('data-autoplay', 'used', { timeout: 30_000 });
    // Longer than the 30 measured frames and the 360 ms rewind that would start an autoplay.
    await page.evaluate(() => new Promise<void>((resolve) => {
      let left = 90;
      const frame = () => (--left <= 0 ? resolve() : requestAnimationFrame(frame));
      requestAnimationFrame(frame);
    }));
    expect(await heroState(page)).toBe('rest');
    expect(await page.evaluate(() => document.getAnimations().length)).toBe(0);
  });

  test('givenSaveData_whenLoaded_thenNoAutoplay', async ({ page }) => {
    await page.addInitScript(() => Object.defineProperty(navigator, 'connection', { get: () => ({ saveData: true }) }));
    await page.goto('/');
    await page.waitForTimeout(2500);
    expect(await heroState(page)).toBe('rest');
  });

  test('givenHeroRunning_whenItPlays_thenNoLayoutShift', async ({ page, browserName }) => {
    test.skip(browserName !== 'chromium', 'The Layout Instability API is Chromium only');
    await page.goto('/');
    await waitForState(page, 'playing');
    // Every shift from the start of playback to its rest frame (the controls row is reserved in the
    // markup, and the animation changes only opacity, transform and stroke offsets).
    await page.evaluate(() => {
      (window as unknown as { shift: number }).shift = 0;
      new PerformanceObserver((list) => {
        for (const entry of list.getEntries() as (PerformanceEntry & { value: number })[]) (window as unknown as { shift: number }).shift += entry.value;
      }).observe({ type: 'layout-shift' });
    });
    await waitForState(page, 'rest');
    expect(await page.evaluate(() => (window as unknown as { shift: number }).shift)).toBe(0);
  });

  test('givenHeroRunning_whenControlsUsed_thenEachInteractionPaintsWithin200Ms', async ({ page, browserName }) => {
    test.skip(browserName !== 'chromium', 'The Event Timing API is measured in Chromium');
    await page.addInitScript(() => {
      (window as unknown as { interactions: number[] }).interactions = [];
      new PerformanceObserver((list) => {
        for (const entry of list.getEntries() as (PerformanceEntry & { interactionId?: number })[]) {
          if (entry.interactionId) (window as unknown as { interactions: number[] }).interactions.push(entry.duration);
        }
      }).observe({ type: 'event', durationThreshold: 16, buffered: true } as PerformanceObserverInit);
    });
    await page.goto('/');
    await waitForState(page, 'playing');
    for (const action of ['toggle', 'next', 'next', 'previous', 'restart', 'toggle']) {
      await hero(page).locator(`[data-action="${action}"]`).click();
      await page.waitForTimeout(150);
    }
    const durations = await page.evaluate(() => (window as unknown as { interactions: number[] }).interactions);
    // INP's "good" threshold; entries under 16 ms are not reported at all.
    expect(Math.max(0, ...durations)).toBeLessThan(200);
  });

  test('givenResizeAcrossTheBreakpoint_whenPlaying_thenTheOtherCompositionContinues', async ({ page }) => {
    await page.goto('/');
    await waitForState(page, 'playing');
    await page.setViewportSize(PHONE);
    await expect(hero(page).locator('.fig--narrow')).toBeVisible();
    await expect.poll(() => hero(page).evaluate((element) => document.getAnimations()
      .some((animation) => element.querySelector('.fig--narrow')!.contains((animation.effect as KeyframeEffect).target)))).toBe(true);
  });

  test('givenTextEnlargedWhilePlaying_whenTheCompositionSwitches_thenTheShownOneAnimates', async ({ page }) => {
    // Rebase review L1: the compositions follow the page's width in rem, so enlarged text alone
    // switches them, in both directions.
    await page.goto('/');
    await waitForState(page, 'playing');
    const animatesIn = (composition: string) => hero(page).evaluate((element, name) => document.getAnimations()
      .some((animation) => element.querySelector(`.fig--${name}`)!.contains((animation.effect as KeyframeEffect).target)), composition);
    await page.evaluate(() => { document.documentElement.style.fontSize = '200%'; });
    await expect(hero(page).locator('.fig--narrow')).toBeVisible();
    await expect.poll(() => animatesIn('narrow')).toBe(true);
    await page.evaluate(() => { document.documentElement.style.fontSize = ''; });
    await expect(hero(page).locator('.fig--wide')).toBeVisible();
    await expect.poll(() => animatesIn('wide')).toBe(true);
  });

  test('givenStepTrack_whenShownFrom1200To2560Pixels_thenEveryLabelFitsItsStep', async ({ page }) => {
    // Rebase review L2.
    for (const width of [1200, 1440, 1920, 2560]) {
      await page.setViewportSize({ width, height: 900 });
      await page.goto('/');
      const misfits = await page.locator('.player__chip').evaluateAll((chips) => chips
        .filter((chip) => chip.scrollWidth > chip.clientWidth + 1 || chip.getBoundingClientRect().width < 8).map((chip) => chip.textContent));
      expect(misfits, `at ${width}px`).toEqual([]);
      await expect(page.locator('.player__track')).toBeVisible();
    }
  });

  for (const theme of ['dark', 'light'] as const) {
    test(`givenHeroInTheme_${theme}_whenScannedDuringAndAfterTheAnimation_thenNoSeriousOrCriticalViolation`, async ({ page }) => {
      await page.addInitScript((value) => window.localStorage.setItem('hr-theme', value), theme);
      await page.goto('/');
      await waitForState(page, 'playing');
      // While it runs.
      await page.waitForTimeout(2500);
      const running = await new AxeBuilder({ page }).include('hero-lifecycle').withTags(AXE_TAGS).analyze();
      // Paused on the frame of a step (the attempts), with the details layer on.
      await waitForState(page, 'rest');
      await hero(page).locator('[data-action="previous"]').click();
      await page.getByText('Show technical details').click();
      const paused = await new AxeBuilder({ page }).include('hero-lifecycle').withTags(AXE_TAGS).analyze();
      // After: the rest frame.
      await hero(page).locator('[data-action="next"]').click();
      await waitForState(page, 'rest');
      const after = await new AxeBuilder({ page }).include('hero-lifecycle').withTags(AXE_TAGS).analyze();
      const serious = [...running.violations, ...paused.violations, ...after.violations].filter((violation) => violation.impact === 'serious' || violation.impact === 'critical');
      expect(serious.map((violation) => `${violation.id}: ${violation.nodes.map((node) => node.target.join(' ')).join(', ')}`)).toEqual([]);
    });
  }

  test('givenEveryCue_whenBuilt_thenItsElementExistsInBothCompositions', async ({ page }) => {
    await page.goto('/');
    const missing = await hero(page).evaluate((element) => {
      const { cues } = JSON.parse((element as HTMLElement).dataset.choreography!) as { cues: { key: string; kind: string }[] };
      // The stacked composition has no store bracket and no step markers past 3.
      const narrowOnlyAbsent = new Set(['store-tx', 'step-4', 'step-5', 'step-6']);
      const problems: string[] = [];
      for (const composition of ['wide', 'narrow']) {
        const svg = element.querySelector(`.fig--${composition}`)!;
        for (const cue of cues) {
          const attribute = cue.kind === 'travel' ? 'data-path' : 'data-k';
          if (composition === 'narrow' && narrowOnlyAbsent.has(cue.key)) continue;
          if (svg.querySelector(`[${attribute}="${cue.key}"]`) === null) problems.push(`${composition}: ${cue.key}`);
        }
      }
      return problems;
    });
    expect(missing).toEqual([]);
  });
});

test.describe('hero on a phone', () => {
  test.use({ viewport: PHONE, isMobile: true, hasTouch: true });
  test.beforeEach(async ({ page }) => {
    await fixAutoplayGate(page);
  });

  test('givenViewportUnder768_whenLoaded_thenKeyFrameVisibleAboveFoldAndNoAutoplayBeforeInView', async ({ page }) => {
    await page.goto('/');
    const box = await hero(page).locator('.fig--narrow').boundingBox();
    expect(box!.y).toBeLessThan(PHONE.height);
    await page.waitForTimeout(1500);
    expect(await heroState(page)).toBe('rest');
    await hero(page).locator('.fig--narrow').evaluate((element) => element.scrollIntoView({ block: 'start' }));
    await waitForState(page, 'playing');
  });
});

test.describe('hero under reduced motion', () => {
  test.use({ viewport: WIDE, reducedMotion: 'reduce' });

  test('givenReducedMotion_whenPageLoads_thenHeroShowsFinalFrameAndTranscript', async ({ page }) => {
    await page.goto('/');
    await page.waitForTimeout(1500);
    expect(await heroState(page)).toBe('rest');
    expect(await page.evaluate(() => document.getAnimations().length)).toBe(0);
    await expect(hero(page).locator('[data-transcript]')).toHaveAttribute('open', '');
    await expect(hero(page).locator('[data-transcript-step]')).toHaveCount(6);
    await expect(hero(page).locator('.fig--wide').getByText('Delivered, cycle 1', { exact: true })).toBeVisible();
    expect(Number(await hero(page).locator('.fig--wide [data-k="c-final"]').evaluate((element) => getComputedStyle(element).opacity))).toBe(1);
  });

  test('givenReducedMotion_whenStepping_thenStepsJumpWithoutTweening', async ({ page }) => {
    await page.goto('/');
    await hero(page).locator('[data-action="previous"]').click();
    // No particle and no running animation: the frame is set at once.
    await expect(hero(page).locator('.particle')).toHaveCount(0);
    expect(await running(page)).toBe(0);
    await expect(hero(page).locator('[data-transcript-step="5"]')).toHaveAttribute('aria-current', 'step');
  });
});

test.describe('hero without JavaScript', () => {
  test.use({ viewport: WIDE, javaScriptEnabled: false });

  test('givenNoJavaScript_whenPageLoads_thenTranscriptListsEveryStepAndNoControlIsReachable', async ({ page }) => {
    await page.goto('/');
    await expect(hero(page).locator('[data-transcript-step]')).toHaveCount(6);
    await expect(hero(page).locator('[data-player]')).toBeHidden();
    for (const action of ['toggle', 'previous', 'next', 'restart']) await expect(hero(page).locator(`[data-action="${action}"]`)).toBeHidden();
    await expect(hero(page).locator('.fig--wide')).toHaveAttribute('role', 'img');
    await expect(hero(page).locator('.fig--wide').getByText('Delivered, cycle 1', { exact: true })).toBeVisible();
  });
});
