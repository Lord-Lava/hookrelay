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

export default defineConfig({
  testDir: 'e2e',
  forbidOnly: true,
  retries: 0,
  workers: 3,
  timeout: 60_000,
  outputDir: 'build/e2e/test-results',
  reporter: [['list'], ['junit', { outputFile: 'build/e2e/junit.xml' }], ['json', { outputFile: 'build/e2e/results.json' }]],
  use: { baseURL: `http://127.0.0.1:${PORT}`, trace: 'off', screenshot: 'only-on-failure' },
  webServer: {
    command: `node scripts/serve.ts --port ${PORT}`,
    url: `http://127.0.0.1:${PORT}/robots.txt`,
    reuseExistingServer: false,
    timeout: 30_000,
  },
  projects: [
    { name: 'chromium', use: { ...devices['Desktop Chrome'] }, grepInvert: /ReaderTextSize/ },
    { name: 'firefox', use: { ...devices['Desktop Firefox'] }, grepInvert: /ReaderTextSize/ },
    { name: 'webkit', use: { ...devices['Desktop Safari'] }, grepInvert: /ReaderTextSize/ },
    // A reader's own text size: Firefox with its default font size doubled (16 to 32 px), the
    // browser setting behind text enlargement (maintainer review F02). Only the large-text tests run.
    {
      name: 'firefox-large-text',
      grep: /ReaderTextSize/,
      use: {
        ...devices['Desktop Firefox'],
        launchOptions: { firefoxUserPrefs: { 'font.size.variable.x-western': 32, 'font.size.monospace.x-western': 26 } },
      },
    },
  ],
});
