import { defineConfig, devices } from '@playwright/test';

/**
 * End-to-end tests of the dashboard (step F.3 of docs/FRONTEND_PLAN.md, H.7) against the full stack
 * of deploy/compose.prod.yml with deploy/compose.smoke.yml: Caddy with its internal CA serving
 * app.localhost, auth.localhost and api.localhost, the frontend image, Keycloak, the backend,
 * PostgreSQL and RabbitMQ. `scripts/verify-dashboard-e2e.py` starts that stack and runs these tests
 * in the digest-pinned Playwright image of the same version as `@playwright/test`, inside Caddy's
 * network namespace, so every `*.localhost` host name reaches Caddy on 127.0.0.1:443; never run them
 * against a shared or production stack.
 *
 * `ignoreHTTPSErrors` is set only because the stack's certificates come from Caddy's internal CA.
 * Traces are off: a trace would record the session cookie and the tokens of the requests.
 */
const outputRoot = process.env['HOOKRELAY_E2E_OUTPUT_DIR'] ?? 'build/e2e';

// The test hosts resolve to the loopback address in Caddy's network namespace. Chromium and Firefox
// resolve *.localhost to loopback themselves; the rules make that explicit for both browsers.
const LOCAL_HOSTS = ['app.localhost', 'auth.localhost', 'api.localhost', 'evil.localhost'];

export default defineConfig({
  testDir: 'e2e',
  globalSetup: './e2e/global-setup.ts',
  forbidOnly: true,
  retries: 0,
  // One browser at a time: every test signs in (the invitation journeys twice, and the stash counts
  // too), and the dashboard allows 30 sign-in starts per minute per client address (FRONTEND_PLAN
  // section 7); all tests share one address. Two workers, as in F.3, ran into the limit with F.4's
  // journeys; e2e/support.ts still waits it out when it applies.
  workers: 1,
  timeout: 60_000,
  expect: { timeout: 15_000 },
  outputDir: `${outputRoot}/test-results`,
  reporter: [
    ['list'],
    ['html', { outputFolder: `${outputRoot}/html-report`, open: 'never' }],
    ['junit', { outputFile: `${outputRoot}/junit.xml` }],
  ],
  use: {
    baseURL: 'https://app.localhost',
    ignoreHTTPSErrors: true,
    trace: 'off',
    screenshot: 'only-on-failure',
  },
  projects: [
    {
      name: 'chromium',
      use: {
        ...devices['Desktop Chrome'],
        launchOptions: { args: [`--host-resolver-rules=${LOCAL_HOSTS.map((host) => `MAP ${host} 127.0.0.1`).join(',')}`] },
      },
    },
    {
      name: 'firefox',
      use: {
        ...devices['Desktop Firefox'],
        launchOptions: { firefoxUserPrefs: { 'network.dns.localDomains': LOCAL_HOSTS.join(',') } },
      },
    },
  ],
});
