import { defineConfig, devices } from '@playwright/test';

/**
 * End-to-end tests of the built site (docs/DEVELOPER_DOCS_PLAN.md Section 8.2, docs-site-e2e): the
 * static build is served by scripts/serve.ts with the generated _headers applied, and every page is
 * checked in Chromium and Firefox for axe violations, CSP violations, requests that leave the
 * origin, keyboard journeys, reflow and the performance budget. The browsers come from the
 * digest-pinned Playwright image of the same version as @playwright/test
 * (scripts/verify-dashboard-e2e.py's PLAYWRIGHT_IMAGE); never `npx playwright install`.
 */
const PORT = 4321;

export default defineConfig({
  testDir: 'e2e',
  forbidOnly: true,
  retries: 0,
  workers: 2,
  timeout: 60_000,
  outputDir: 'build/e2e/test-results',
  reporter: [['list'], ['junit', { outputFile: 'build/e2e/junit.xml' }]],
  use: { baseURL: `http://127.0.0.1:${PORT}`, trace: 'off', screenshot: 'only-on-failure' },
  webServer: {
    command: `node scripts/serve.ts --port ${PORT}`,
    url: `http://127.0.0.1:${PORT}/release.json`,
    reuseExistingServer: false,
    timeout: 30_000,
  },
  projects: [
    { name: 'chromium', use: { ...devices['Desktop Chrome'] } },
    { name: 'firefox', use: { ...devices['Desktop Firefox'] } },
  ],
});
