import { defineConfig, devices } from '@playwright/test';

/**
 * End-to-end gates of the built marketing site (plan 14; MW.2): the build is served by
 * scripts/serve.ts with dist/_headers applied and gzip, and every page is checked in Chromium,
 * Firefox and WebKit for axe violations in both themes, CSP violations, requests that leave the
 * origin, keyboard journeys, reflow at eight widths and with enlarged text, the theme bootstrap,
 * fonts and byte budgets. The browsers come from the digest-pinned Playwright image
 * (scripts/e2e-in-container.sh).
 */
const PORT = 4323;
/**
 * The visual regression project (e2e/visual.spec.ts) runs only when scripts/visual-in-container.sh
 * sets MARKETING_VISUAL=1: its baselines are Chromium renders of the linux/amd64 image, so the other
 * runs, which use the machine's own architecture, leave it out.
 */
const VISUAL = process.env.MARKETING_VISUAL === '1';
/** Results of the visual run (with the expected, actual and diff images of a failure) go apart from the e2e run's. */
const RESULTS = VISUAL ? 'build/visual' : 'build/e2e';
const visualProject = {
  name: 'visual',
  testMatch: /visual\.spec\.ts$/,
  // One file per baseline, named by the test (e2e/visual/home-dark-1440.png).
  snapshotPathTemplate: '{testDir}/visual/{arg}{ext}',
  use: { ...devices['Desktop Chrome'], deviceScaleFactor: 1 },
};

export default defineConfig({
  testDir: 'e2e',
  forbidOnly: true,
  retries: 0,
  workers: 3,
  timeout: 60_000,
  outputDir: `${RESULTS}/test-results`,
  reporter: [['list'], ['junit', { outputFile: `${RESULTS}/junit.xml` }], ['json', { outputFile: `${RESULTS}/results.json` }]],
  use: { baseURL: `http://127.0.0.1:${PORT}`, trace: 'off', screenshot: 'only-on-failure' },
  // A missing or changed baseline is never written unless --update-snapshots is passed on purpose
  // (README, "Visual regression").
  updateSnapshots: 'none',
  expect: {
    // The difference policy of the visual baselines (README, "Visual regression"): a pixel differs
    // when its colour moves by more than 0.02 in YIQ space, and no such pixel is allowed. At
    // Playwright's default threshold, 0.2, a shift of 12 in one channel of the dark accent passed; at
    // 0.02 it failed. A 25-pixel allowance let square controls (the control radius at 0 px instead
    // of 4 px) pass on 31 of the first set's 71 captures, and repeated runs were pixel-identical, so
    // there is none: should a CI runner's rasteriser differ, a capture gets its own measured
    // allowance, recorded beside it, never a global one. Pixelmatch leaves out anti-aliased pixels,
    // so a change confined to anti-aliased edges (a 1 px smaller radius), like a colour shift under
    // the threshold, can still pass the screenshots; the exact token snapshots
    // (e2e/visual/tokens-*.json) catch it when it comes through a design token. Words are the copy
    // gates' job; this suite guards layout, colour, type and figures. Animations are left as they
    // are ('allow'): the suite captures only once none runs, and Figure 1 holds each step as paused
    // animations at a set time, which 'disabled' would finish and so jump to the end.
    toHaveScreenshot: { threshold: 0.02, maxDiffPixels: 0, animations: 'allow', caret: 'hide', scale: 'css' },
  },
  webServer: {
    // WebKit gets no Cross-Origin-Opener-Policy: with it, page.goto sometimes never ends (scripts/serve.ts, OPENER_POLICY).
    command: `node scripts/serve.ts --port ${PORT} --webkit-without-opener-policy`,
    url: `http://127.0.0.1:${PORT}/robots.txt`,
    reuseExistingServer: false,
    timeout: 30_000,
  },
  projects: [
    { name: 'chromium', use: { ...devices['Desktop Chrome'] }, grepInvert: /ReaderTextSize/, testIgnore: /visual\.spec\.ts$/ },
    { name: 'firefox', use: { ...devices['Desktop Firefox'] }, grepInvert: /ReaderTextSize/, testIgnore: /visual\.spec\.ts$/ },
    // Twice the time: with three workers on a CI runner, WebKit takes seconds for one click on /playground/,
    // and its longest test took 59.7 s in a passing run (5 to 17 s on a workstation).
    { name: 'webkit', timeout: 120_000, use: { ...devices['Desktop Safari'] }, grepInvert: /ReaderTextSize/, testIgnore: /visual\.spec\.ts$/ },
    // A reader's own text size: Firefox with its default font size doubled (16 to 32 px), the
    // browser setting behind text enlargement (maintainer review F02). Only the large-text tests run.
    {
      name: 'firefox-large-text',
      grep: /ReaderTextSize/,
      testIgnore: /visual\.spec\.ts$/,
      use: {
        ...devices['Desktop Firefox'],
        launchOptions: { firefoxUserPrefs: { 'font.size.variable.x-western': 32, 'font.size.monospace.x-western': 26 } },
      },
    },
    ...(VISUAL ? [visualProject] : []),
  ],
});
