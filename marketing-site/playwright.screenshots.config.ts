import { defineConfig, devices } from '@playwright/test';
import base from './playwright.config.ts';

/**
 * The homepage with the dashboard screenshots switched on, as scripts/screenshots-test.ts built it with
 * fixture images (README, "Dashboard screenshots"): the section's own tests, and every homepage test of
 * e2e/site.spec.ts (axe, CSP, foreign requests, reflow, enlarged text, zoom, byte budgets) again.
 *   scripts/e2e-in-container.sh --config playwright.screenshots.config.ts
 */
const server = base.webServer as { command: string };
const RESULTS = 'build/e2e-screenshots';

// One object: defineConfig(base, …) would keep base's own server and projects too.
export default defineConfig({
  ...base,
  testDir: '.',
  testIgnore: '**/build/**',
  testMatch: ['e2e/site.spec.ts', 'e2e-screenshots/*.spec.ts'],
  outputDir: `${RESULTS}/test-results`,
  reporter: [['list'], ['junit', { outputFile: `${RESULTS}/junit.xml` }]],
  webServer: { ...base.webServer, command: `${server.command} --dist build/screenshots-on/marketing-site/dist` } as typeof base.webServer,
  projects: [['chromium', 'Desktop Chrome'], ['firefox', 'Desktop Firefox'], ['webkit', 'Desktop Safari']].map(([name, device]) => ({
    name: name!, use: { ...devices[device!] }, grep: /givenPage_\/_|dashboard screenshots/, grepInvert: /ReaderTextSize/,
  })),
});
