import { createHash, X509Certificate } from 'node:crypto';
import { existsSync, readFileSync } from 'node:fs';
import path from 'node:path';
import { defineConfig, devices } from '@playwright/test';

/**
 * The scripted quickstart and the dashboard-tour screenshots (docs/DEVELOPER_DOCS_PLAN.md Sections
 * 5.3 and 5.5): Playwright against the end-to-end stack that scripts/verify-docs-quickstart.py
 * starts (deploy/compose.prod.yml with deploy/compose.smoke.yml, the receiver of
 * scripts/smoke-receiver.py as receiver.example.com), in the digest-pinned Playwright image inside
 * Caddy's network namespace, so every *.localhost host reaches Caddy on 127.0.0.1:443. Never run it
 * against a shared or production stack.
 *
 * Chromium trusts the run's own CA, Caddy's internal one, and nothing else besides the system's:
 * the image's Chromium reads its trust from an NSS database (not from NODE_EXTRA_CA_CERTS), and
 * the image has no certutil to add to one, so the browser is given the SHA-256 hashes of the CA's
 * root and intermediate public keys (--ignore-certificate-errors-spki-list), which the harness
 * writes into the state directory. No certificate error is ignored for any other key.
 * Traces and failure screenshots are off: they would record the API key and the signing secret
 * that the quickstart shows once. Chromium only: the scripted run proves the page's commands, and
 * the dashboard's own suite covers both browsers.
 */
const outputRoot = process.env['DOCS_E2E_OUTPUT_DIR'] ?? 'build/quickstart';
const LOCAL_HOSTS = ['app.localhost', 'auth.localhost', 'api.localhost'];
const CA_FILES = ['caddy-root.crt', 'caddy-intermediate.crt'];

/** The base64 SHA-256 of each CA certificate's public key (SPKI), from the run's state directory. */
function caKeyHashes(): string[] {
  const state = process.env['DOCS_E2E_STATE'];
  if (state === undefined) return [];
  return CA_FILES.map((name) => path.join(state, name)).filter((file) => existsSync(file)).map((file) =>
    createHash('sha256').update(new X509Certificate(readFileSync(file)).publicKey.export({ type: 'spki', format: 'der' })).digest('base64'));
}

const chromiumArguments = [`--host-resolver-rules=${LOCAL_HOSTS.map((host) => `MAP ${host} 127.0.0.1`).join(',')}`];
const keyHashes = caKeyHashes();
if (keyHashes.length > 0) chromiumArguments.push(`--ignore-certificate-errors-spki-list=${keyHashes.join(',')}`);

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
        launchOptions: { args: chromiumArguments },
      },
    },
  ],
});
