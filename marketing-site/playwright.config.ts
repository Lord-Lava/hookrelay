import { defineConfig, devices } from '@playwright/test';

/**
 * End-to-end gates of the built marketing site (plan 14; MW.2): the build is served by
 * scripts/serve.ts with dist/_headers applied and gzip, and every page is checked in Chromium,
 * Firefox and WebKit for axe violations in both themes, CSP violations, requests that leave the
 * origin, keyboard journeys, reflow at six widths, the theme bootstrap, fonts and byte budgets. The
 * browsers come from the digest-pinned Playwright image (scripts/e2e-in-container.sh).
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
    { name: 'chromium', use: { ...devices['Desktop Chrome'] } },
    { name: 'firefox', use: { ...devices['Desktop Firefox'] } },
    { name: 'webkit', use: { ...devices['Desktop Safari'] } },
  ],
});
