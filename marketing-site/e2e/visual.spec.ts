// Deterministic visual regression (MW.3; maintainer authorisation of 2026-12-15, section 14, decision
// 172, and the trimmed capture set of decision 320). The whole page is captured only for the homepage
// at 1440 px in both themes. Every other page is captured as its first screen at 1440 and 390 px in
// both themes, the homepage's first screen at 390, 1280, 1024 and 768 px, and the sections that carry
// the design and the claims are captured as elements: Figure 1 (at each step, with its technical
// details, on a phone, with motion allowed and without JavaScript), the header and the 390 px menu,
// the footer, the signing listing, Figure 4, the first chapter of /how-it-works/, the playground's
// scenario list, the simulator per scenario family, the signature-lab section, Figure 3 and the
// early-access form. Token snapshots pin every design token and the computed styles of the main
// text and control roles in both themes, which a screenshot at threshold 0.02 can miss (a small
// colour shift, an anti-aliased radius change).
//
// Only frozen states are compared: a fixed clock, loaded fonts, no running animation and discrete
// steps; under reduced motion nothing tweens and the hero rests at its final frame, and with motion
// allowed the hero's autoplay is kept from starting (openWithMotion), so it rests there too. Never an
// in-flight frame.
//
// Runs only in the "visual" project of playwright.config.ts, which scripts/visual-in-container.sh
// selects: Chromium of the digest-pinned Playwright image for linux/amd64 (the CI runner's platform),
// offline, at a device pixel ratio of 1. The baselines are e2e/visual/*.png and *.json. The difference
// policy, the blind spots and the review rule for changing a baseline are in the README ("Visual
// regression").
import { expect, test, type Locator, type Page } from '@playwright/test';

/** The pages other than the homepage, captured as their first screen. */
const PAGES = ['/how-it-works/', '/playground/', '/security/', '/early-access/', '/design-partners/', '/faq/', '/privacy/', '/terms/', '/404.html'];
/**
 * Pixels a first screen at 1440 px may differ by, for captures where the CI runners' rasterisers were measured to
 * differ (README, "Visual regression", difference policy); every other capture allows none. The rounded top corners
 * of the waitlist form's card: 27 faint edge pixels moved on 2026-12-28, and pixelmatch counted 1 of them, once in
 * each theme. 2 leaves room for the other corner and stays below the 4 pixels that square controls change.
 */
const MEASURED_DIFFERENCE: Readonly<Record<string, number>> = { '/early-access/': 2 };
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

/**
 * Captures the part of `container` from its top edge to the bottom of `last`, one of its
 * descendants: Figure 1 down to its playback controls or its details switch (the caption text and
 * transcript below are the same at every step and are in the homepage's whole-page capture), or a
 * page's first chapter. `bleed` widens the clip on both sides, for list markers that the browser
 * paints outside the container's box.
 */
async function captureUpTo(page: Page, container: Locator, last: Locator, name: string, bleed = 0): Promise<void> {
  await page.evaluate(() => document.querySelector<HTMLElement>('header.header')?.style.setProperty('position', 'static', 'important'));
  // At the top of the page every sticky element (the "On this page" index) sits where the flow puts
  // it; a whole-page capture does not need the part in view.
  await page.evaluate(() => window.scrollTo(0, 0));
  const [top, bottom, scrollY] = await Promise.all([container.boundingBox(), last.boundingBox(), page.evaluate(() => window.scrollY)]);
  if (top === null || bottom === null) throw new Error(`captureUpTo: ${name} has no box`);
  const y = Math.floor(top.y + scrollY);
  const x = Math.max(0, Math.floor(top.x) - bleed);
  const clip = { x, y, width: Math.ceil(top.x + top.width) + bleed - x, height: Math.ceil(bottom.y + bottom.height + scrollY) - y };
  await expect(page).toHaveScreenshot(name, { fullPage: true, clip });
}

const slug = (path: string): string => (path === '/' ? 'home' : path.replace(/^\/|\/$/g, '').replace(/\.html$/, '').replace(/\//g, '-'));
const hero = (page: Page): Locator => page.locator('hero-lifecycle');
const figure = (page: Page): Locator => hero(page).locator('.instrument');
const sim = (page: Page): Locator => page.locator('delivery-simulator');
const lab = (page: Page): Locator => page.locator('signature-lab');
/** The lab's check panel: its inputs and verdict, without the published sample listed below it. */
const labCheck = (page: Page): Locator => lab(page).locator('[aria-labelledby="lab-title"]');

async function open(page: Page, path: string, theme: Theme | 'system'): Promise<void> {
  await page.clock.setFixedTime(FIXED_TIME);
  await page.addInitScript((value) => window.localStorage.setItem('hr-theme', value), theme);
  await page.goto(path, { waitUntil: 'networkidle' });
  // The list of countries and the end dates are data, checked by scripts/check-countries.ts: a sample stands in its place, so a
  // change of them needs no new baseline.
  await page.evaluate(() => {
    const list = document.querySelector('[data-countries]');
    if (list !== null) list.textContent = list.textContent.replace(/:.*$/, ': Firstland, Secondland, Thirdland and Fourthland.');
    const dates = document.querySelector('[data-end-dates]');
    if (dates !== null) dates.textContent = dates.textContent.replace(/\d{1,2} [A-Z][a-z]+ \d{4}/g, '30 September 2030');
  });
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

// ==================== HOMEPAGE ====================

for (const theme of THEMES) {
  test.describe(`homepage in the ${theme} theme`, () => {
    test.describe('desktop', () => {
      test.use({ viewport: DESKTOP, colorScheme: theme });
      // The only whole-page capture: every section's desktop composition, Figure 1's final frame
      // with its transcript open, the signing listing and the footer.
      test(`givenHomepage_InTheme_${theme}_whenRenderedAt1440_thenTheWholePageMatchesItsBaseline`, async ({ page }) => {
        await open(page, '/', theme);
        await expect(page).toHaveScreenshot(`home-${theme}-1440.png`, { fullPage: true });
      });
    });

    test.describe('phone', () => {
      test.use({ viewport: PHONE, colorScheme: theme, isMobile: true, hasTouch: true });
      test(`givenHomepage_InTheme_${theme}_whenRenderedAt390_thenItsFirstScreenMatchesItsBaseline`, async ({ page }) => {
        await open(page, '/', theme);
        await expect(page).toHaveScreenshot(`home-viewport-${theme}-390.png`);
      });
    });
  });
}

// The first screen at the intermediate widths, where the header's navigation changes and the hero
// reflows (the page below reflows as at 1440 or 390 px). Layout does not depend on the theme, whose
// colours the 1440 and 390 px captures and the token snapshot pin, so one theme suffices.
for (const width of [1280, 1024, 768]) {
  test.describe(`homepage's first screen at ${width} px`, () => {
    test.use({ viewport: { width, height: 900 }, colorScheme: 'dark' });
    test(`givenHomepage_InTheme_dark_whenRenderedAt${width}_thenItsFirstScreenMatchesItsBaseline`, async ({ page }) => {
      await open(page, '/', 'dark');
      await expect(page).toHaveScreenshot(`home-viewport-dark-${width}.png`);
    });
  });
}

// ==================== OTHER PAGES ====================

for (const theme of THEMES) {
  test.describe(`pages in the ${theme} theme`, () => {
    test.describe('desktop', () => {
      test.use({ viewport: DESKTOP, colorScheme: theme });
      for (const path of PAGES) {
        test(`givenPage_${slug(path)}_InTheme_${theme}_whenRenderedAt1440_thenItsFirstScreenMatchesItsBaseline`, async ({ page }) => {
          await open(page, path, theme);
          await expect(page).toHaveScreenshot(`${slug(path)}-viewport-${theme}-1440.png`, { maxDiffPixels: MEASURED_DIFFERENCE[path] ?? 0 });
        });
      }
    });

    test.describe('phone', () => {
      test.use({ viewport: PHONE, colorScheme: theme, isMobile: true, hasTouch: true });
      for (const path of PAGES) {
        test(`givenPage_${slug(path)}_InTheme_${theme}_whenRenderedAt390_thenItsFirstScreenMatchesItsBaseline`, async ({ page }) => {
          await open(page, path, theme);
          await expect(page).toHaveScreenshot(`${slug(path)}-viewport-${theme}-390.png`);
        });
      }
    });
  });
}

// ==================== HEADER, MENU AND FOOTER ====================

for (const theme of THEMES) {
  test.describe(`site chrome in the ${theme} theme`, () => {
    test.describe('desktop', () => {
      test.use({ viewport: DESKTOP, colorScheme: theme });
      // A content page, so the current page's navigation item is marked.
      test(`givenHeader_InTheme_${theme}_whenRenderedAt1440_thenTheNavigationMatchesItsBaseline`, async ({ page }) => {
        await open(page, '/how-it-works/', theme);
        await expect(page.locator('header.header')).toHaveScreenshot(`header-${theme}-1440.png`);
      });
    });

    test.describe('phone', () => {
      test.use({ viewport: PHONE, colorScheme: theme, isMobile: true, hasTouch: true });
      test(`givenMenu_InTheme_${theme}_whenOpenedAt390_thenItMatchesItsBaseline`, async ({ page }) => {
        await open(page, '/', theme);
        await page.locator('.header__menu-button').click();
        await expect(page.locator('#site-menu')).toBeVisible();
        await settled(page);
        await expect(page).toHaveScreenshot(`menu-${theme}-390.png`);
      });

      test(`givenFooter_InTheme_${theme}_whenRenderedAt390_thenItMatchesItsBaseline`, async ({ page }) => {
        await open(page, '/', theme);
        await captureElement(page, page.locator('footer.footer'), `footer-${theme}-390.png`);
      });
    });
  });
}

// ==================== HOMEPAGE SECTIONS ON A PHONE ====================

test.describe('homepage sections on a phone', () => {
  test.use({ viewport: PHONE, colorScheme: 'dark', isMobile: true, hasTouch: true });
  // The code tabs at 390 px (the homepage's whole-page capture shows them at 1440 px in both themes).
  test('givenSigningListing_InTheme_dark_whenRenderedAt390_thenTheCodeTabsMatchTheirBaseline', async ({ page }) => {
    await open(page, '/', 'dark');
    await captureElement(page, page.locator('#signatures .sign__grid'), 'signing-dark-390.png');
  });

  // Figure 4, the delivery record, whose table scrolls inside its region at this width.
  test('givenDeliveryRecord_InTheme_dark_whenRenderedAt390_thenFigure4MatchesItsBaseline', async ({ page }) => {
    await open(page, '/', 'dark');
    await captureElement(page, page.locator('#failures .failures__shot'), 'delivery-record-dark-390.png');
  });
});

// ==================== HOW IT WORKS ====================

test.describe('how it works', () => {
  test.use({ viewport: DESKTOP, colorScheme: 'dark' });
  // The chapter layout below the first screen: the "On this page" index beside the first chapter
  // (its number, heading, summary and claim list); the other chapters use the same components.
  test('givenFirstChapter_InTheme_dark_whenRenderedAt1440_thenTheChapterLayoutMatchesItsBaseline', async ({ page }) => {
    await open(page, '/how-it-works/', 'dark');
    await captureUpTo(page, page.locator('.hiw'), page.locator('.hiw__chapter').first(), 'how-it-works-chapter-dark-1440.png', 40);
  });
});

// ==================== FIGURE 1 ====================

test.describe('Figure 1', () => {
  test.use({ viewport: DESKTOP });

  // The final frame under reduced motion is part of the homepage's whole-page capture. The detail
  // layer's layout does not depend on the theme, whose colours the token snapshots pin.
  test('givenTechnicalDetailsOn_InTheme_dark_whenRendered_thenTheDetailLayerMatchesItsBaseline', async ({ page }) => {
    await open(page, '/', 'dark');
    await page.getByText('Show technical details').click();
    await expect(hero(page).locator('.fig--wide .detail').first()).toBeVisible();
    await settled(page);
    await captureUpTo(page, figure(page), hero(page).locator('.switch'), 'hero-details-dark-1440.png');
  });

  // Every step of the sequence, reached with the figure's own discrete controls: under reduced
  // motion a step is set at once, so each frame is exact. Step 6 is the rest frame. The stage and the
  // controls (the step track shows the current step); the transcript's marking of the current step
  // is asserted here and seen at step 6 in the whole-page capture.
  for (let step = 1; step <= 5; step += 1) {
    test(`givenHeroStep_${step}_whenSteppedTo_thenItsFrameMatchesItsBaseline`, async ({ page }) => {
      await open(page, '/', 'dark');
      for (let back = 6; back > step; back -= 1) await hero(page).locator('[data-action="previous"]').click();
      await expect(hero(page).locator(`[data-transcript-step="${step}"]`)).toHaveAttribute('aria-current', 'step');
      await settled(page);
      await captureUpTo(page, figure(page), hero(page).locator('.instrument__controls'), `hero-step-${step}-dark-1440.png`);
    });
  }

  // The narrow composition with its transcript open; with motion allowed it is captured in both
  // themes (transcript closed) below.
  test.describe('phone composition', () => {
    test.use({ viewport: PHONE, isMobile: true, hasTouch: true, colorScheme: 'dark' });
    test('givenHeroOnPhone_InTheme_dark_whenRendered_thenTheNarrowFinalFrameMatchesItsBaseline', async ({ page }) => {
      await open(page, '/', 'dark');
      await expect(hero(page).locator('.fig--narrow')).toBeVisible();
      await captureElement(page, figure(page), 'hero-final-dark-390.png');
    });
  });
});

// ==================== PLAYGROUND ====================

test.describe('playground', () => {
  test.use({ viewport: DESKTOP });
  // One scenario per family of the twelve, each at its final step (the simulator opens a scenario
  // there; every run is seeded): delivery outcomes (mixed outcomes: a success, retries and a dead
  // letter), retries (retry exhaustion), duplicates (an idempotency conflict) and replays (a replay
  // that fails again). All four in the dark theme, mixed outcomes in the light theme too.
  const FAMILIES: [number, string, readonly Theme[]][] = [
    [1, 'mixed', THEMES],
    [5, 'retry-exhaustion', ['dark']],
    [8, 'idempotency-conflict', ['dark']],
    [10, 'replay-fails-again', ['dark']],
  ];

  for (const [index, name, themes] of FAMILIES) {
    for (const theme of themes) {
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
  }

  for (const theme of THEMES) {
    test(`givenSignatureLab_InTheme_${theme}_whenTheVectorVerifies_thenTheAcceptedStateMatchesItsBaseline`, async ({ page }) => {
      await page.emulateMedia({ colorScheme: theme });
      await open(page, '/playground/', theme);
      await expect(lab(page).locator('[data-lab-verdict]')).toHaveAttribute('data-state', 'accepted');
      await settled(page);
      // The whole section once (its heading, the known-answer vectors, the OpenSSL listing and the
      // lab with its published sample); the lab's check panel in the other theme.
      await captureElement(page, theme === 'dark' ? page.locator('#signature-lab') : labCheck(page), `lab-accepted-${theme}-1440.png`);
    });

    test(`givenRetryTimeline_InTheme_${theme}_whenRendered_thenFigure3MatchesItsBaseline`, async ({ page }) => {
      await page.emulateMedia({ colorScheme: theme });
      await open(page, '/playground/', theme);
      await captureElement(page, page.locator('#retry-policy figure'), `retry-timeline-${theme}-1440.png`);
    });
  }

  // The list of the twelve scenarios, down to its third item (the other nine repeat the
  // composition): the section heading, the numbered items and their rules.
  test('givenScenarioList_InTheme_dark_whenRendered_thenItsCompositionMatchesItsBaseline', async ({ page }) => {
    await open(page, '/playground/', 'dark');
    await captureUpTo(page, page.locator('#scenarios'), page.locator('#scenarios li').nth(2), 'scenarios-dark-1440.png');
  });

  test('givenSignatureLab_InTheme_dark_whenTheBodyIsTampered_thenTheRejectedStateMatchesItsBaseline', async ({ page }) => {
    await open(page, '/playground/', 'dark');
    await lab(page).getByRole('button', { name: 'Change one byte of the body' }).click();
    await expect(lab(page).locator('[data-lab-verdict]')).toHaveAttribute('data-state', 'rejected');
    await lab(page).locator('[data-field="body"]').blur();
    await settled(page);
    await captureElement(page, labCheck(page), 'lab-rejected-dark-1440.png');
  });

  test.describe('phone composition', () => {
    test.use({ viewport: PHONE, colorScheme: 'dark', isMobile: true, hasTouch: true });

    test('givenSimulatorPreset_mixed_OnPhone_whenShownAtItsFinalStep_thenMatchesItsBaseline', async ({ page }) => {
      await open(page, '/playground/', 'dark');
      await expect(sim(page)).toHaveAttribute('data-ready', '');
      await sim(page).locator('[data-sim-scenario]').selectOption('1');
      await expect(sim(page).locator('[data-action="next"]')).toHaveAttribute('aria-disabled', 'true');
      await settled(page);
      await captureElement(page, sim(page), 'simulator-mixed-dark-390.png');
    });

    test('givenSignatureLab_OnPhone_whenTheVectorVerifies_thenTheAcceptedStateMatchesItsBaseline', async ({ page }) => {
      await open(page, '/playground/', 'dark');
      await expect(lab(page).locator('[data-lab-verdict]')).toHaveAttribute('data-state', 'accepted');
      await settled(page);
      await captureElement(page, labCheck(page), 'lab-accepted-dark-390.png');
    });

    test('givenRetryTimeline_OnPhone_whenRendered_thenFigure3MatchesItsBaseline', async ({ page }) => {
      await open(page, '/playground/', 'dark');
      await captureElement(page, page.locator('#retry-policy figure'), 'retry-timeline-dark-390.png');
    });
  });
});

// ==================== EARLY ACCESS ====================

test.describe('early-access form on a phone', () => {
  test.use({ viewport: PHONE, colorScheme: 'dark', isMobile: true, hasTouch: true });
  // The live form at rest (MW.4), before the challenge loads; at 1440 px it is part of the page's first screen.
  test('givenWaitlistForm_InTheme_dark_whenRenderedAt390_thenItsRestingStateMatchesItsBaseline', async ({ page }) => {
    await open(page, '/early-access/', 'dark');
    await captureElement(page, page.locator('#waitlist'), 'early-access-form-dark-390.png');
  });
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

// With motion allowed only Figure 1 differs from the reduced-motion homepage (its transcript is
// closed; the page below moves up by the transcript's height), so the figure is captured, not the
// whole page.
test.describe('with motion allowed', () => {
  test.use({ reducedMotion: 'no-preference' });

  for (const theme of THEMES) {
    test.describe(`desktop in the ${theme} theme`, () => {
      test.use({ viewport: DESKTOP, colorScheme: theme });
      test(`givenMotionAllowed_InTheme_${theme}_whenHeroAtRestAt1440_thenTheHeroMatchesItsBaseline`, async ({ page }) => {
        await openWithMotion(page, '/', theme);
        await captureElement(page, figure(page), `hero-motion-${theme}-1440.png`);
      });
    });

    test.describe(`phone in the ${theme} theme`, () => {
      test.use({ viewport: PHONE, colorScheme: theme, isMobile: true, hasTouch: true });
      test(`givenMotionAllowed_InTheme_${theme}_whenHeroAtRestAt390_thenTheHeroMatchesItsBaseline`, async ({ page }) => {
        await openWithMotion(page, '/', theme);
        await captureElement(page, figure(page), `hero-motion-${theme}-390.png`);
      });
    });
  }
});

// ==================== WITHOUT JAVASCRIPT ====================

// The parts that render differently without JavaScript: the header (no theme control), Figure 1's
// static figure, the signing samples (stacked, not tabs) and the signature lab's static method. The
// simulator is hidden.
test.describe('without JavaScript', () => {
  test.use({ viewport: DESKTOP, javaScriptEnabled: false, colorScheme: 'dark' });
  const PARTS: [string, string, string][] = [
    ['/', 'header.header', 'header-nojs-dark-1440.png'],
    ['/', 'hero-lifecycle .instrument', 'hero-nojs-dark-1440.png'],
    ['/playground/', 'signature-lab [aria-labelledby="lab-title"]', 'lab-nojs-dark-1440.png'],
  ];
  for (const [path, selector, name] of PARTS) {
    test(`givenNoJavaScript_${name.replace(/-nojs-dark-1440\.png$/, '')}_whenRendered_thenTheStaticRenderingMatchesItsBaseline`, async ({ page }) => {
      await page.goto(path, { waitUntil: 'networkidle' });
      // The screenshot itself waits for the web fonts.
      await captureElement(page, page.locator(selector), name);
    });
  }

  // The samples stacked under their own headings, down to the second (the other two repeat it).
  test('givenNoJavaScript_signing_whenRendered_thenTheStackedSamplesMatchTheirBaseline', async ({ page }) => {
    await page.goto('/', { waitUntil: 'networkidle' });
    await captureUpTo(page, page.locator('#signatures .sign__grid'), page.locator('#signatures [data-tab-panel]').nth(1), 'signing-nojs-dark-1440.png');
  });
});

// ==================== DESIGN TOKENS ====================

/**
 * Elements whose computed text and control styles are pinned, by role. A token reassigned to another
 * role (the lede in the tertiary colour, for example) changes these even when the token values stay.
 */
const ROLES: [string, string][] = [
  ['page', 'body'],
  ['header', 'header.header'],
  ['navigation link', '.header__nav a'],
  ['category', '.hero__category'],
  ['display heading', '.hero__headline'],
  ['lede', '.hero__lede'],
  ['note', '.hero__note'],
  ['primary button', '.hero__actions .button--primary'],
  ['secondary button', '.hero__actions .button--secondary'],
  ['instrument', 'hero-lifecycle .instrument'],
  ['section heading', '#signing-heading'],
  ['section lead', '#signatures .section__lead'],
  ['listing', '#signatures pre'],
  ['footer', 'footer.footer'],
];
const PROPERTIES = ['color', 'background-color', 'border-top-color', 'border-top-width', 'border-top-left-radius', 'font-family', 'font-size', 'font-weight', 'line-height', 'letter-spacing'];

interface TokenSnapshot {
  theme: string | null;
  tokens: Record<string, string>;
  styles: Record<string, Record<string, string> | null>;
}

/**
 * Every custom property the style sheets define on :root (in any theme or media block), with its
 * computed value on this page, and the computed styles of the roles above.
 */
async function readTokens(page: Page, prefixes: readonly string[] = ['--hr-']): Promise<TokenSnapshot> {
  return page.evaluate(
    ({ roles, properties, prefixes }) => {
      const names = new Set<string>();
      const collect = (rules: CSSRuleList): void => {
        for (const rule of rules) {
          if (rule instanceof CSSStyleRule && rule.selectorText.split(',').some((selector) => selector.trim().startsWith(':root'))) {
            for (const property of rule.style) if (prefixes.some((prefix) => property.startsWith(prefix))) names.add(property);
          }
          if ('cssRules' in rule) collect((rule as CSSGroupingRule).cssRules);
        }
      };
      for (const sheet of document.styleSheets) collect(sheet.cssRules);
      const root = getComputedStyle(document.documentElement);
      const tokens = Object.fromEntries([...names].sort().map((name) => [name, root.getPropertyValue(name).trim()]));
      const styles = Object.fromEntries(
        roles.map(([role, selector]) => {
          const element = document.querySelector(selector);
          if (element === null) return [role, null];
          const style = getComputedStyle(element);
          return [role, Object.fromEntries(properties.map((property) => [property, style.getPropertyValue(property)]))];
        }),
      );
      return { theme: document.documentElement.dataset.theme ?? null, tokens, styles };
    },
    { roles: ROLES, properties: PROPERTIES, prefixes },
  );
}

const snapshotText = (value: unknown): string => `${JSON.stringify(value, null, 2)}\n`;

for (const theme of THEMES) {
  test.describe(`design tokens in the ${theme} theme`, () => {
    test.use({ viewport: DESKTOP, colorScheme: theme });
    // Exact: any change, however small, fails until the snapshot is rewritten and reviewed like a
    // baseline. Read under reduced motion, so the duration tokens are 0 s here (see below).
    test(`givenHomepage_InTheme_${theme}_whenTokensAreRead_thenTheyMatchTheirSnapshot`, async ({ page }) => {
      await open(page, '/', theme);
      const snapshot = await readTokens(page);
      expect(snapshot.theme).toBe(theme);
      expect(Object.keys(snapshot.tokens).length).toBeGreaterThan(100);
      for (const [role] of ROLES) expect(snapshot.styles[role], role).not.toBeNull();
      expect(snapshotText(snapshot)).toMatchSnapshot(`tokens-${theme}.json`);
    });

    // The "system" choice repeats the light roles in a prefers-color-scheme block of tokens.css;
    // with this theme preferred it must resolve exactly as the explicit choice does.
    test(`givenSystemTheme_WithPreference_${theme}_whenTokensAreRead_thenTheyEqualTheExplicitTheme`, async ({ page, context }) => {
      await open(page, '/', theme);
      const explicit = await readTokens(page);
      const system = await context.newPage();
      await open(system, '/', 'system');
      const followed = await readTokens(system);
      expect(followed.theme).toBe('system');
      expect(followed.tokens).toEqual(explicit.tokens);
      expect(followed.styles).toEqual(explicit.styles);
    });
  });
}

// The motion tokens with motion allowed (under reduced motion they are 0 s).
test.describe('motion tokens', () => {
  test.use({ viewport: DESKTOP, colorScheme: 'dark', reducedMotion: 'no-preference' });
  test('givenMotionAllowed_whenMotionTokensAreRead_thenTheyMatchTheirSnapshot', async ({ page }) => {
    await openWithMotion(page, '/', 'dark');
    const { tokens } = await readTokens(page, ['--hr-duration-', '--hr-easing-']);
    expect(Object.keys(tokens).length).toBeGreaterThan(3);
    expect(Object.values(tokens).filter((value) => /^0m?s$/.test(value))).toEqual([]);
    expect(snapshotText(tokens)).toMatchSnapshot('tokens-motion.json');
  });
});
