import { defineConfig, devices } from '@playwright/test';

/**
 * The scripted quickstart and the dashboard-tour screenshots (docs/DEVELOPER_DOCS_PLAN.md Sections
 * 5.3 and 5.5): Playwright against the end-to-end stack that scripts/verify-docs-quickstart.py
 * starts (deploy/compose.prod.yml with deploy/compose.smoke.yml, the receiver of
 * scripts/smoke-receiver.py as receiver.example.com), in the digest-pinned Playwright image inside
 * Caddy's network namespace, so every *.localhost host reaches Caddy on 127.0.0.1:443. Never run it
 * against a shared or production stack.
 *
 * `ignoreHTTPSErrors` is set only because the stack's certificates come from Caddy's internal CA.
 * Traces and failure screenshots are off: they would record the API key and the signing secret
 * that the quickstart shows once. Chromium only: the scripted run proves the page's commands, and
 * the dashboard's own suite covers both browsers.
 */
const outputRoot = process.env['HOOKRELAY_DOCS_E2E_OUTPUT_DIR'] ?? 'build/quickstart';
const LOCAL_HOSTS = ['app.localhost', 'auth.localhost', 'api.localhost'];

export default defineConfig({
  testDir: 'e2e-quickstart',
  globalSetup: './e2e-quickstart/global-setup.ts',
  forbidOnly: true,
  retries: 0,
  workers: 1,
  timeout: 240_000,
  expect: { timeout: 15_000 },
  outputDir: `${outputRoot}/test-results`,
  reporter: [['list'], ['junit', { outputFile: `${outputRoot}/junit.xml` }]],
  use: {
    baseURL: 'https://app.localhost',
    ignoreHTTPSErrors: true,
    trace: 'off',
    screenshot: 'off',
    locale: 'en-GB',
    timezoneId: 'UTC',
  },
  projects: [
    {
      name: 'chromium',
      use: {
        ...devices['Desktop Chrome'],
        launchOptions: { args: [`--host-resolver-rules=${LOCAL_HOSTS.map((host) => `MAP ${host} 127.0.0.1`).join(',')}`] },
      },
    },
  ],
});
