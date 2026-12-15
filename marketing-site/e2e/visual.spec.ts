// Deterministic visual regression (MW.3; maintainer authorisation of 2026-12-15, section 14, and
// decision 172): every page in both themes at 1440 and 390 px, the homepage's first screen at 1280
// and 1024 px and the whole homepage at 768 px, Figure 1 at rest, at each of its steps and with its
// technical details, the simulator's preset states, the signature lab's accepted and rejected states,
// and the homepage and playground without JavaScript, all under reduced motion; and, with motion
// allowed (what most visitors see: the hero's transcript closed), the homepage at 1440 and 390 px
// and Figure 1's final frame, in both themes. Only frozen states are compared: a fixed clock, loaded
// fonts, no running animation and discrete steps; under reduced motion nothing tweens and the hero
// rests at its final frame, and with motion allowed the hero's autoplay is kept from starting
// (openWithMotion), so it rests there too. Never an in-flight frame.
//
// Runs only in the "visual" project of playwright.config.ts, which scripts/visual-in-container.sh
// selects: Chromium of the digest-pinned Playwright image for linux/amd64 (the CI runner's platform),
// offline, at a device pixel ratio of 1. The baselines are e2e/visual/*.png. The difference policy
// and the review rule for changing a baseline are in the README ("Visual regression").
import { expect, test, type Locator, type Page } from '@playwright/test';

const PAGES = ['/', '/how-it-works/', '/playground/', '/security/', '/early-access/', '/design-partners/', '/faq/', '/privacy/', '/terms/', '/404.html'];
const THEMES = ['dark', 'light'] as const;
type Theme = (typeof THEMES)[number];
const DESKTOP = { width: 1440, height: 900 };
const PHONE = { width: 390, height: 844 };
/** Every visual test sees this time, so nothing that reads the clock can drift between runs. */
const FIXED_TIME = new Date('2026-12-01T09:00:00Z');

/**
 * Captures one element. The sticky header would otherwise be painted over the element wherever the
 * capture scrolls; static, it keeps its place in the flow, so nothing else moves. Set through the
 * CSSOM, which the page's CSP allows (an injected stylesheet would be refused).
 */
async function captureElement(page: Page, element: Locator, name: string): Promise<void> {
  await page.evaluate(() => document.querySelector<HTMLElement>('header.header')?.style.setProperty('position', 'static', 'important'));
  await expect(element).toHaveScreenshot(name);
}

const slug = (path: string): string => (path === '/' ? 'home' : path.replace(/^\/|\/$/g, '').replace(/\.html$/, '').replace(/\//g, '-'));
const hero = (page: Page): Locator => page.locator('hero-lifecycle');
const sim = (page: Page): Locator => page.locator('delivery-simulator');

async function open(page: Page, path: string, theme: Theme): Promise<void> {
  await page.clock.setFixedTime(FIXED_TIME);
  await page.addInitScript((value) => window.localStorage.setItem('hr-theme', value), theme);
  await page.goto(path, { waitUntil: 'networkidle' });
  await settled(page);
}

/** Fonts loaded, images decoded, the hero at rest and no animation running. */
async function settled(page: Page): Promise<void> {
  await page.evaluate(async () => {
    await document.fonts.ready;
    await Promise.all([...document.images].map((image) => image.decode().catch(() => undefined)));
  });
  // The hero never plays under reduced motion; its state says so once its script has run.
  if ((await hero(page).count()) > 0) await expect(hero(page)).toHaveAttribute('data-state', /^(?:rest|paused)$/);
  await expect.poll(() => page.evaluate(() => document.getAnimations().filter((animation) => animation.playState === 'running').length)).toBe(0);
}

test.use({ reducedMotion: 'reduce', deviceScaleFactor: 1 });

// ==================== PAGES ====================

for (const theme of THEMES) {
  test.describe(`pages in the ${theme} theme`, () => {
    test.describe('desktop', () => {
      test.use({ viewport: DESKTOP, colorScheme: theme });
      for (const path of PAGES) {
        test(`givenPage_${slug(path)}_InTheme_${theme}_whenRenderedAt1440_thenMatchesItsBaseline`, async ({ page }) => {
          await open(page, path, theme);
          await expect(page).toHaveScreenshot(`${slug(path)}-${theme}-1440.png`, { fullPage: true });
        });
      }
    });

    test.describe('phone', () => {
      test.use({ viewport: PHONE, colorScheme: theme, isMobile: true, hasTouch: true });
      for (const path of PAGES) {
        test(`givenPage_${slug(path)}_InTheme_${theme}_whenRenderedAt390_thenMatchesItsBaseline`, async ({ page }) => {
          await open(page, path, theme);
          await expect(page).toHaveScreenshot(`${slug(path)}-${theme}-390.png`, { fullPage: true });
        });
      }
    });

    // The first screen at the two intermediate desktop widths (the page below it reflows as at
    // 1440 px), and the whole page at the tablet width, where the sections change composition.
    for (const width of [1280, 1024]) {
      test.describe(`homepage's first screen at ${width} px`, () => {
        test.use({ viewport: { width, height: 900 }, colorScheme: theme });
        test(`givenHomepage_InTheme_${theme}_whenRenderedAt${width}_thenItsFirstScreenMatchesItsBaseline`, async ({ page }) => {
          await open(page, '/', theme);
          await expect(page).toHaveScreenshot(`home-viewport-${theme}-${width}.png`);
        });
      });
    }

    test.describe('homepage at 768 px', () => {
      test.use({ viewport: { width: 768, height: 900 }, colorScheme: theme });
      test(`givenHomepage_InTheme_${theme}_whenRenderedAt768_thenMatchesItsBaseline`, async ({ page }) => {
        await open(page, '/', theme);
        await expect(page).toHaveScreenshot(`home-${theme}-768.png`, { fullPage: true });
      });
    });
  });
}

// ==================== FIGURE 1 ====================

test.describe('Figure 1', () => {
  test.use({ viewport: DESKTOP });

  for (const theme of THEMES) {
    test(`givenHeroAtRest_InTheme_${theme}_whenRendered_thenTheFinalFrameMatchesItsBaseline`, async ({ page }) => {
      await page.emulateMedia({ colorScheme: theme });
      await open(page, '/', theme);
      await captureElement(page, hero(page).locator('.instrument'), `hero-final-${theme}-1440.png`);
    });

    test(`givenTechnicalDetailsOn_InTheme_${theme}_whenRendered_thenTheDetailLayerMatchesItsBaseline`, async ({ page }) => {
      await page.emulateMedia({ colorScheme: theme });
      await open(page, '/', theme);
      await page.getByText('Show technical details').click();
      await expect(hero(page).locator('.fig--wide .detail').first()).toBeVisible();
      await settled(page);
      await captureElement(page, hero(page).locator('.instrument'), `hero-details-${theme}-1440.png`);
    });
  }

  // Every step of the sequence, reached with the figure's own discrete controls: under reduced
  // motion a step is set at once, so each frame is exact. Step 6 is the rest frame.
  for (let step = 1; step <= 5; step += 1) {
    test(`givenHeroStep_${step}_whenSteppedTo_thenItsFrameMatchesItsBaseline`, async ({ page }) => {
      await open(page, '/', 'dark');
      for (let back = 6; back > step; back -= 1) await hero(page).locator('[data-action="previous"]').click();
      await expect(hero(page).locator(`[data-transcript-step="${step}"]`)).toHaveAttribute('aria-current', 'step');
      await settled(page);
      await captureElement(page, hero(page).locator('.instrument'), `hero-step-${step}-dark-1440.png`);
    });
  }

  test.describe('phone composition', () => {
    test.use({ viewport: PHONE, isMobile: true, hasTouch: true });
    for (const theme of THEMES) {
      test(`givenHeroOnPhone_InTheme_${theme}_whenRendered_thenTheNarrowFinalFrameMatchesItsBaseline`, async ({ page }) => {
        await page.emulateMedia({ colorScheme: theme });
        await open(page, '/', theme);
        await expect(hero(page).locator('.fig--narrow')).toBeVisible();
        await captureElement(page, hero(page).locator('.instrument'), `hero-final-${theme}-390.png`);
      });
    }
  });
});

// ==================== PLAYGROUND ====================

test.describe('playground', () => {
  test.use({ viewport: DESKTOP });
  // Mixed outcomes, retry exhaustion, an idempotency conflict and a replay that fails again, each at
  // its final step (the simulator opens a scenario there; every run is seeded).
  const PRESETS: [number, string][] = [[1, 'mixed'], [5, 'retry-exhaustion'], [8, 'idempotency-conflict'], [10, 'replay-fails-again']];

  for (const theme of THEMES) {
    for (const [index, name] of PRESETS) {
      test(`givenSimulatorPreset_${name}_InTheme_${theme}_whenShownAtItsFinalStep_thenMatchesItsBaseline`, async ({ page }) => {
        await page.emulateMedia({ colorScheme: theme });
        await open(page, '/playground/', theme);
        await expect(sim(page)).toHaveAttribute('data-ready', '');
        await sim(page).locator('[data-sim-scenario]').selectOption(String(index));
        await expect(sim(page).locator('[data-action="next"]')).toHaveAttribute('aria-disabled', 'true');
        await settled(page);
        await captureElement(page, sim(page), `simulator-${name}-${theme}-1440.png`);
      });
    }

    test(`givenSignatureLab_InTheme_${theme}_whenTheVectorVerifies_thenTheAcceptedStateMatchesItsBaseline`, async ({ page }) => {
      await page.emulateMedia({ colorScheme: theme });
      await open(page, '/playground/', theme);
      const lab = page.locator('signature-lab');
      await expect(lab.locator('[data-lab-verdict]')).toHaveAttribute('data-state', 'accepted');
      await settled(page);
      await captureElement(page, lab, `lab-accepted-${theme}-1440.png`);
    });

    test(`givenSignatureLab_InTheme_${theme}_whenTheBodyIsTampered_thenTheRejectedStateMatchesItsBaseline`, async ({ page }) => {
      await page.emulateMedia({ colorScheme: theme });
      await open(page, '/playground/', theme);
      const lab = page.locator('signature-lab');
      await lab.getByRole('button', { name: 'Change one byte of the body' }).click();
      await expect(lab.locator('[data-lab-verdict]')).toHaveAttribute('data-state', 'rejected');
      await lab.locator('[data-field="body"]').blur();
      await settled(page);
      await captureElement(page, lab, `lab-rejected-${theme}-1440.png`);
    });
  }
});

// ==================== DEFAULT MOTION ====================

/**
 * Opens a page with motion allowed and keeps the hero's one autoplay from starting through the
 * hero's own eligibility check: two logical processors or fewer mean motion is not welcome
 * (motionWelcome in src/scripts/hero-lifecycle.ts). The figure then stays at rest on its final
 * frame with its transcript closed, as a visitor sees it before (and after) the autoplay.
 */
async function openWithMotion(page: Page, path: string, theme: Theme): Promise<void> {
  await page.addInitScript(() => Object.defineProperty(navigator, 'hardwareConcurrency', { get: () => 2, configurable: true }));
  await open(page, path, theme);
  expect(await page.evaluate(() => matchMedia('(prefers-reduced-motion: reduce)').matches)).toBe(false);
  await expect(hero(page)).toHaveAttribute('data-state', 'rest');
  await expect(hero(page)).not.toHaveAttribute('data-autoplay', /.*/);
  await expect(hero(page).locator('details[data-transcript]')).not.toHaveAttribute('open', /.*/);
}

test.describe('with motion allowed', () => {
  test.use({ reducedMotion: 'no-preference' });

  for (const theme of THEMES) {
    test.describe(`desktop in the ${theme} theme`, () => {
      test.use({ viewport: DESKTOP, colorScheme: theme });
      test(`givenMotionAllowed_InTheme_${theme}_whenHomepageRenderedAt1440_thenMatchesItsBaseline`, async ({ page }) => {
        await openWithMotion(page, '/', theme);
        await expect(page).toHaveScreenshot(`home-motion-${theme}-1440.png`, { fullPage: true });
      });

      test(`givenMotionAllowed_InTheme_${theme}_whenHeroAtRest_thenTheFinalFrameMatchesItsBaseline`, async ({ page }) => {
        await openWithMotion(page, '/', theme);
        await captureElement(page, hero(page).locator('.instrument'), `hero-final-motion-${theme}-1440.png`);
      });
    });

    test.describe(`phone in the ${theme} theme`, () => {
      test.use({ viewport: PHONE, colorScheme: theme, isMobile: true, hasTouch: true });
      test(`givenMotionAllowed_InTheme_${theme}_whenHomepageRenderedAt390_thenMatchesItsBaseline`, async ({ page }) => {
        await openWithMotion(page, '/', theme);
        await expect(page).toHaveScreenshot(`home-motion-${theme}-390.png`, { fullPage: true });
      });
    });
  }
});

// ==================== WITHOUT JAVASCRIPT ====================

test.describe('without JavaScript', () => {
  test.use({ viewport: DESKTOP, javaScriptEnabled: false, colorScheme: 'dark' });
  for (const path of ['/', '/playground/']) {
    test(`givenNoJavaScript_${slug(path)}_whenRendered_thenTheStaticPageMatchesItsBaseline`, async ({ page }) => {
      await page.goto(path, { waitUntil: 'networkidle' });
      // The screenshot itself waits for the web fonts.
      await expect(page).toHaveScreenshot(`${slug(path)}-nojs-dark-1440.png`, { fullPage: true });
    });
  }
});
