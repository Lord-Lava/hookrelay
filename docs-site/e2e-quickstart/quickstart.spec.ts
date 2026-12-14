import { spawnSync } from 'node:child_process';
import { existsSync, mkdtempSync, readFileSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import path from 'node:path';
import { expect, test, type Page } from '@playwright/test';
import { check } from '../scripts/check-quickstart.ts';
import { executedText, isPageCommand, quickstartCommands, type QuickstartBlock, type QuickstartCommand, type RunValues } from '../scripts/lib/quickstart.ts';
import { reference } from '../src/reference/model.ts';
import {
  API, createApiKey, createOrganization, createProject, createSubscribedEndpoint, openProjectPage, required, signIn, users, writeState,
} from './support.ts';

/**
 * The scripted quickstart (docs/DEVELOPER_DOCS_PLAN.md Section 5.3, DD.3): a fresh account follows
 * the built quickstart page against the end-to-end stack. Steps 1 to 3 and 5 happen in the
 * dashboard as the page describes them; steps 4 and 6 run the page's own commands, taken from the
 * built page (never retyped), with only the documented placeholders replaced by the run's values
 * (scripts/lib/quickstart.ts proves that by reversing the substitution). The run fails when the
 * page's commands fail the static check, a command fails, the signature does not verify, or steps 1
 * to 6 take longer than the plan's 60 seconds of machine time. Commands are passed to sh on standard
 * input, so neither the key nor the secret appears in a process's arguments, and a failure reports
 * the exit status and the redacted output only.
 */
const BUDGET_MS = 60_000;
const VERIFY_SAMPLE = new URL('../samples/shell/verify.sh', import.meta.url);

interface ReceivedRequest {
  path: string;
  headers: Record<string, string>;
  body_b64: string;
}

/** Runs one step's commands with sh in `directory`; curl trusts the stack's internal CA. */
function runStep(step: string, script: string, directory: string, secrets: readonly string[]): string {
  const result = spawnSync('sh', ['-s'], {
    input: `${script}\n`, cwd: directory, encoding: 'utf8', timeout: 30_000,
    env: { PATH: process.env['PATH'] ?? '/usr/bin:/bin', HOME: directory, CURL_CA_BUNDLE: required('HOOKRELAY_DOCS_E2E_CA_FILE') },
  });
  const redact = (text: string) => secrets.reduce((redacted, secret) => redacted.replaceAll(secret, '[redacted]'), text);
  if (result.status !== 0) {
    throw new Error(`${step} exited ${result.status ?? result.signal ?? 'without a status'}: ${redact(`${result.stdout}${result.stderr}`).slice(0, 600)}`);
  }
  return result.stdout;
}

/** The request the receiver logged for an event (scripts/smoke-receiver.py's requests.jsonl). */
async function receivedRequest(eventId: string): Promise<ReceivedRequest> {
  let found: ReceivedRequest | undefined;
  await expect.poll(() => {
    const file = required('HOOKRELAY_DOCS_E2E_RECEIVER_LOG');
    // The receiver creates its log with the first request it records.
    const log = existsSync(file) ? readFileSync(file, 'utf8') : '';
    found = log.split('\n').filter((line) => line !== '').map((line) => JSON.parse(line) as ReceivedRequest)
      .find((entry) => entry.path === '/hook/ok' && Buffer.from(entry.body_b64, 'base64').toString('utf8').includes(eventId));
    return found !== undefined;
  }, { message: 'the receiver logged the delivery', timeout: 20_000, intervals: [250, 500] }).toBe(true);
  return found!;
}

/** Waits until the project's deliveries page shows a delivered delivery. */
async function expectDelivered(page: Page): Promise<void> {
  await expect.poll(async () => {
    await page.reload();
    // The page streams its table after the heading; count only once the table (or its empty state) is shown.
    await expect(page.getByRole('heading', { level: 1, name: 'Deliveries' })).toBeVisible();
    await expect(page.getByRole('main').getByText('Loading…')).toHaveCount(0);
    return page.getByRole('main').getByText('Delivered', { exact: true }).count();
  }, { message: 'the dashboard shows the delivery as delivered', timeout: 30_000, intervals: [500, 1_000] }).toBeGreaterThan(0);
}

function command(commands: readonly QuickstartCommand[], id: QuickstartBlock): QuickstartCommand {
  const found = commands.find((entry) => entry.id === id);
  if (found === undefined) throw new Error(`the quickstart page has no ${id} command`);
  return found;
}

/** The text a step executes for one block, checked to be the page's text with only placeholders replaced. */
function executed(block: QuickstartCommand, values: Partial<RunValues>): string {
  const text = executedText(block, values);
  expect(isPageCommand(block, text, values), `${block.id} is the page's command with only its placeholders replaced`).toBe(true);
  return text;
}

test('givenFreshAccount_whenQuickstartFollowed_thenSignatureVerifiedWithinBudget', { tag: '@quickstart' }, async ({ page }) => {
  // Given: the built page's commands, which pass the static check of every build
  const html = readFileSync(new URL('../dist/quickstart/index.html', import.meta.url), 'utf8');
  expect(check(html, reference())).toEqual([]);
  const { commands } = quickstartCommands(html);
  const user = users()['quickstart']!;
  await signIn(page, user, '/onboarding');
  const work = mkdtempSync(path.join(tmpdir(), 'quickstart-'));
  const started = Date.now();

  // When: step 1, a project (a fresh account creates its organization first)
  await createOrganization(page, 'Acme Shop');
  const projectId = await createProject(page, 'checkout', 'Production');
  // step 2, an API key, shown once
  await openProjectPage(page, 'API keys');
  const apiKey = await createApiKey(page, 'Quickstart key');
  // step 3, an endpoint subscribed to order.created; its signing secret is shown once
  await openProjectPage(page, 'Endpoints');
  const secret = await createSubscribedEndpoint(page, `${required('HOOKRELAY_DOCS_E2E_RECEIVER_ORIGIN')}/hook/ok`, 'Order events', 'order.created');
  writeState('quickstart.json', { projectId, apiKey });
  // step 4, the page's export line and curl command
  const sendValues = { API_BASE: API, API_KEY: apiKey };
  const step4 = [executed(command(commands, 'environment'), sendValues), executed(command(commands, 'send-event'), sendValues)].join('\n');
  const accepted = JSON.parse(runStep('step 4', step4, work, [apiKey])) as { eventId?: string; status?: string };
  // step 5, the delivery in the dashboard
  await openProjectPage(page, 'Deliveries');
  await expectDelivered(page);
  // step 6, the received request checked with the page's commands and the guide's OpenSSL script
  const request = await receivedRequest(accepted.eventId ?? '');
  writeFileSync(path.join(work, 'body.json'), Buffer.from(request.body_b64, 'base64'));
  writeFileSync(path.join(work, 'verify.sh'), readFileSync(VERIFY_SAMPLE));
  const verifyValues = {
    WEBHOOK_SECRET: secret, WEBHOOK_ID: request.headers['webhook-id'] ?? '',
    WEBHOOK_TIMESTAMP: request.headers['webhook-timestamp'] ?? '', WEBHOOK_SIGNATURE: request.headers['webhook-signature'] ?? '',
  };
  const step6 = [executed(command(commands, 'captured-request'), verifyValues), executed(command(commands, 'verify'), verifyValues)].join('\n');
  const verified = runStep('step 6', step6, work, [secret]);
  const elapsedMs = Date.now() - started;
  writeFileSync(path.join(required('HOOKRELAY_DOCS_E2E_OUTPUT_DIR'), 'quickstart-timing.json'),
    `${JSON.stringify({ elapsedMs, budgetMs: BUDGET_MS, projectId })}\n`);

  // Then: the event was accepted, the signature verified, and within the plan's budget
  expect(accepted.status).toBe('ACCEPTED');
  expect(verified.trim()).toBe('signature verified');
  expect(elapsedMs, 'steps 1 to 6 in milliseconds of machine time').toBeLessThanOrEqual(BUDGET_MS);
});
