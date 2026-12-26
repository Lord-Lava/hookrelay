import { defineConfig, devices } from '@playwright/test';

/**
 * The headless browser steps of the delegated conductor (docs/operations/staging-game-day.md,
 * section 1, Delegated conductor (P11), item 3, "Headless browser"), run only by
 * scripts/game-day/gd-browser.py in the pinned Playwright image as the caller's own user.
 *
 * Trace, video, screenshots and HAR are off; nothing of a page is kept: the test output directory
 * is the container's /tmp (a tmpfs that ends with the container) and is never preserved. The
 * reporter prints only the step's title and passed or failed with the step's fixed code, never an
 * error message (a failed navigation's message holds its URL, and the invitation link carries its
 * token in the fragment). HTTPS errors are not ignored.
 */
export default defineConfig({
  testDir: '.',
  testMatch: 'gd-steps.spec.ts',
  forbidOnly: true,
  fullyParallel: false,
  retries: 0,
  workers: 1,
  timeout: 300_000,
  expect: { timeout: 20_000 },
  outputDir: '/tmp/gd-results',
  preserveOutput: 'never',
  quiet: true,
  reporter: [['./gd-reporter.ts']],
  use: {
    ...devices['Desktop Chrome'],
    headless: true,
    trace: 'off',
    video: 'off',
    screenshot: 'off',
    acceptDownloads: false,
    serviceWorkers: 'block',
    actionTimeout: 20_000,
    navigationTimeout: 45_000,
  },
  projects: [{ name: 'chromium' }],
});
