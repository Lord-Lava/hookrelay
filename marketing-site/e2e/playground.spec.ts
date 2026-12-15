// The delivery simulator on /playground/ (MW.3 workstream C, authorisation section 11): twelve
// scenarios through the one engine, step-by-step inspection, Play under the page's motion
// controller, the event editor and the replay request with their refusals, determinism, and no
// request, storage or dead control.
import { expect, test, type Page } from '@playwright/test';

const WIDE = { width: 1440, height: 900 };
const sim = (page: Page) => page.locator('delivery-simulator');
const narration = (page: Page) => sim(page).locator('[data-sim-narration]');
const rows = (page: Page) => sim(page).locator('[data-sim-deliveries] tr');

async function open(page: Page, scenario = 0): Promise<void> {
  await page.goto('/playground/');
  await expect(sim(page)).toHaveAttribute('data-ready', '');
  if (scenario !== 0) await sim(page).locator('[data-sim-scenario]').selectOption(String(scenario));
  // The timeline in view (its observer reports it), so playback is not paused for being off screen.
  await sim(page).locator('[data-sim-timeline]').evaluate((element) => element.scrollIntoView({ block: 'center' }));
  await expect(sim(page)).toHaveAttribute('data-in-view', '');
}

async function simState(page: Page): Promise<string | undefined> {
  return sim(page).evaluate((element) => (element as HTMLElement).dataset.state);
}

/**
 * Presses the header's "Pause animations" as a visitor does. Playwright's own click scrolls the page
 * to an element in the sticky header (Chromium and WebKit), which would take the simulator off
 * screen; a visitor's click does not scroll.
 */
async function pressPageControl(page: Page): Promise<void> {
  const box = (await page.locator('.header__motion button').boundingBox())!;
  await page.mouse.click(box.x + box.width / 2, box.y + box.height / 2);
}

async function webhookIds(page: Page): Promise<string[]> {
  return rows(page).locator('td:nth-child(2)').allTextContents();
}

test.use({ viewport: WIDE });

// ==================== SCENARIOS ====================

test('givenPlayground_whenLoaded_thenTheFirstScenarioIsShownAtItsFinalStep', async ({ page }) => {
  await open(page);
  await expect(sim(page).locator('[data-sim-step]')).toHaveText('Step 5 of 5');
  await expect(narration(page)).toContainText('Attempt 1 to endpoint A: 200. Delivered.');
  await expect(rows(page)).toHaveCount(1);
  await expect(rows(page).first()).toContainText('DELIVERED');
  await expect(sim(page).locator('[data-action="next"]')).toHaveAttribute('aria-disabled', 'true');
  await expect(sim(page).getByText('Illustrative simulation')).toBeVisible();
});

test('givenEachScenario_whenChosen_thenItsOutcomeIsShown', async ({ page }) => {
  await open(page);
  const outcomes: [number, RegExp][] = [
    [0, /DELIVERED/], [1, /Attempt 2 to endpoint C: 200\. Delivered\./], [2, /Attempt 6 to endpoint A: 200\. Delivered\./], [3, /HTTP_3XX|HTTP_4XX/],
    [4, /a duplicate to skip|Delivered/], [5, /RETRY_EXHAUSTED/], [6, /RETRY_HORIZON_EXPIRED/], [7, /Idempotent-Replayed: true|Delivered/],
    [8, /409: the same Idempotency-Key with different content\./], [9, /Delivered/], [10, /HTTP_4XX/], [11, /409: the event was accepted more than 30 days ago\./],
  ];
  for (const [index, outcome] of outcomes) {
    await sim(page).locator('[data-sim-scenario]').selectOption(String(index));
    // What the step and the deliveries say, not the option labels.
    await expect(sim(page).locator('.sim__grid')).toContainText(outcome);
  }
});

test('givenTheSameScenario_whenLoadedTwice_thenTheSameRun', async ({ page }) => {
  await open(page, 1);
  const first = await webhookIds(page);
  await open(page, 1);
  expect(await webhookIds(page)).toEqual(first);
  // Another jitter draw is another run of the same scenario: other identifiers, the same outcomes.
  await sim(page).locator('[data-sim-redraw]').click();
  expect(await webhookIds(page)).not.toEqual(first);
  await expect(rows(page).filter({ hasText: 'DELIVERED' })).toHaveCount(3);
  await sim(page).locator('[data-sim-reset]').click();
  expect(await webhookIds(page)).toEqual(first);
});

test('givenAnswerPattern_whenChanged_thenTheRunFollowsIt', async ({ page }) => {
  await open(page);
  await sim(page).locator('[data-sim-answers] select').selectOption('always503');
  await expect(rows(page).first()).toContainText('RETRY_EXHAUSTED');
  await expect(sim(page).locator('[data-sim-step]')).toHaveText(/^Step (\d+) of \1$/);
});

// Plan MW.3 acceptance criterion 2: the 429 answer follows the published retry-after claim. The
// endpoint asks for a one-hour wait each time, and each retry waits that hour, as the narration says.
test('givenAn429AnswerAskingForAnHour_whenSimulated_thenEachRetryWaitsTheRequestedHour', async ({ page }) => {
  await open(page);
  await sim(page).locator('[data-sim-answers] select').selectOption('always429');
  while ((await sim(page).locator('[data-action="previous"]').getAttribute('aria-disabled')) !== 'true') await sim(page).locator('[data-action="previous"]').click();
  const told: string[] = [];
  for (;;) {
    told.push(...await narration(page).locator('li').allTextContents());
    if ((await sim(page).locator('[data-action="next"]').getAttribute('aria-disabled')) === 'true') break;
    await sim(page).locator('[data-action="next"]').click();
  }
  const raised = told.filter((line) => line.startsWith('The response asked for a wait of 1 h, so the wait is '));
  expect(raised.length, told.join('\n')).toBeGreaterThan(0);
  // Every raised wait is at least the hour asked for. Where the cycle's deadline shortens a wait,
  // the simulator says so in a line of its own ('The wait is shortened so that the attempt is sent
  // before the cycle's deadline.', retryClamped in src/content/simulator.ts), which the filter above
  // leaves out, so no raised line may name a shorter wait.
  for (const line of raised) expect(line).toMatch(/so the wait is (?:[1-9]\d* h(?: \d+ min)?|\d+ d.*)\.$/);
  expect(told.some((line) => /\b429\b/.test(line)), 'the 429 answers are narrated').toBe(true);
});

// ==================== STEPS AND PLAYBACK ====================

test('givenStepControls_whenUsed_thenTheStepMovesTheTimelineFollowsAndTheStepIsAnnounced', async ({ page }) => {
  await open(page, 1);
  const later = sim(page).locator('.mark.is-later');
  await expect(later).toHaveCount(0);
  await sim(page).locator('[data-action="previous"]').click();
  await expect(sim(page).locator('[data-sim-step]')).toHaveText('Step 10 of 11');
  expect(await later.count()).toBeGreaterThan(0);
  await expect(sim(page).locator('[data-sim-status]')).not.toHaveText('');
  await expect(sim(page).locator('[data-sim-status]')).toHaveText((await narration(page).locator('li').allTextContents()).join(' '));
  // Playwright does not press a button with aria-disabled="true", which Previous has at the first step.
  while ((await sim(page).locator('[data-action="previous"]').getAttribute('aria-disabled')) !== 'true') await sim(page).locator('[data-action="previous"]').click();
  await expect(sim(page).locator('[data-sim-step]')).toHaveText('Step 1 of 11');
  await expect(sim(page).locator('[data-action="previous"]')).toHaveAttribute('aria-disabled', 'true');
  await expect(narration(page)).toHaveText('Your app sends order.created with Idempotency-Key order-1001.');
  await expect(rows(page)).toHaveCount(3);
  for (const row of await rows(page).all()) await expect(row).toContainText('not created yet: fan-out comes after the 202');
});

test('givenPlay_whenPressed_thenItWalksTheRunFromTheStartAndStopsAtTheEnd', async ({ page }) => {
  await open(page);
  await sim(page).locator('[data-action="toggle"]').click();
  await expect(sim(page).locator('[data-sim-step]')).toHaveText('Step 1 of 5');
  expect(await simState(page)).toBe('playing');
  await expect(sim(page).locator('[data-action="toggle"]')).toHaveAccessibleName('Pause');
  await expect.poll(() => simState(page), { timeout: 15_000 }).toBe('rest');
  await expect(sim(page).locator('[data-sim-step]')).toHaveText('Step 5 of 5');
  await expect(sim(page).locator('[data-action="toggle"]')).toHaveAccessibleName('Play');
});

test('givenPlaying_whenPausedByItsOwnControl_thenThePageLevelReleaseDoesNotResumeIt', async ({ page }) => {
  await open(page, 1);
  await sim(page).locator('[data-action="toggle"]').click();
  await sim(page).locator('[data-action="toggle"]').click();
  expect(await simState(page)).toBe('paused');
  await pressPageControl(page);
  await pressPageControl(page);
  expect(await simState(page)).toBe('paused');
});

test('givenPlaying_whenThePageLevelPauseIsSetAndReleased_thenItStopsAndResumes', async ({ page }) => {
  await open(page, 1);
  await sim(page).locator('[data-action="toggle"]').click();
  await pressPageControl(page);
  expect(await simState(page)).toBe('paused');
  await pressPageControl(page);
  expect(await simState(page)).toBe('playing');
});

test('givenThePageLevelPause_whenTheSimulatorsOwnPlayIsPressed_thenItPlays', async ({ page }) => {
  await open(page, 1);
  await pressPageControl(page);
  await sim(page).locator('[data-action="toggle"]').click();
  expect(await simState(page)).toBe('playing');
});

test('givenPlaying_whenTheTabIsHiddenAndVisibleAgain_thenItPausesAndResumes', async ({ page }) => {
  await open(page, 1);
  await sim(page).locator('[data-action="toggle"]').click();
  const visibility = (state: string) => page.evaluate((value) => {
    Object.defineProperty(document, 'visibilityState', { configurable: true, get: () => value });
    document.dispatchEvent(new Event('visibilitychange'));
  }, state);
  await visibility('hidden');
  expect(await simState(page)).toBe('paused');
  await visibility('visible');
  expect(await simState(page)).toBe('playing');
});

test('givenReducedMotionAndPlay_whenTheTabIsHiddenAndVisibleAgain_thenPlaybackResumes', async ({ page }) => {
  // The precedence of src/scripts/motion.ts: reduced motion stops no playback the visitor started.
  await page.emulateMedia({ reducedMotion: 'reduce' });
  await open(page, 1);
  await sim(page).locator('[data-action="toggle"]').click();
  const visibility = (state: string) => page.evaluate((value) => {
    Object.defineProperty(document, 'visibilityState', { configurable: true, get: () => value });
    document.dispatchEvent(new Event('visibilitychange'));
  }, state);
  await visibility('hidden');
  expect(await simState(page)).toBe('paused');
  await visibility('visible');
  expect(await simState(page)).toBe('playing');
});

test('givenPlay_whenItWalksTheRun_thenThePageDoesNotShift', async ({ page }) => {
  await open(page, 1);
  await page.evaluate(() => {
    const record = window as unknown as { shift: number };
    record.shift = 0;
    new PerformanceObserver((list) => {
      for (const entry of list.getEntries() as (PerformanceEntry & { value: number; hadRecentInput: boolean })[]) if (!entry.hadRecentInput) record.shift += entry.value;
    }).observe({ type: 'layout-shift', buffered: false });
  });
  await sim(page).locator('[data-action="toggle"]').click();
  // The whole run, to its last step.
  await expect.poll(() => simState(page), { timeout: 20_000 }).toBe('rest');
  await expect(sim(page).locator('[data-sim-step]')).toHaveText('Step 11 of 11');
  // Far inside the page budget of 0.05 (authorisation section 16); the narration and the table keep their room.
  expect(await page.evaluate(() => (window as unknown as { shift: number }).shift)).toBeLessThan(0.005);
});

test('givenReducedMotion_whenStepping_thenMarksAndTheCursorDoNotTween', async ({ page }) => {
  await page.emulateMedia({ reducedMotion: 'reduce' });
  await open(page, 1);
  await sim(page).locator('[data-action="previous"]').click();
  const durations = await sim(page).evaluate((element) => [...element.querySelectorAll('.mark, .cursor')].map((mark) => getComputedStyle(mark).transitionDuration));
  expect(new Set(durations)).toEqual(new Set(['0s']));
});

// ==================== EVENT EDITOR AND REPLAY ====================

async function send(page: Page, values: { eventType?: string; key?: string; data?: string }): Promise<string> {
  const form = sim(page).locator('[data-sim-send]');
  if (values.eventType !== undefined) await form.locator('[name="eventType"]').fill(values.eventType);
  if (values.key !== undefined) await form.locator('[name="key"]').fill(values.key);
  if (values.data !== undefined) await form.locator('[name="data"]').fill(values.data);
  await form.getByRole('button', { name: 'Send event' }).click();
  return (await form.locator('[data-sim-send-verdict]').textContent()) ?? '';
}

test('givenTheSameEvent_whenSentAgain_thenTheOriginalEventIsReturned', async ({ page }) => {
  await open(page);
  expect(await send(page, {})).toContain('does not mean that the live API would accept it');
  await expect(narration(page)).toHaveText('Your app sends order.created with Idempotency-Key order-1001.');
  await sim(page).locator('[data-action="next"]').click();
  await expect(narration(page)).toContainText('Idempotent-Replayed: true');
});

test('givenTheSameKeyWithOtherContent_whenSent_thenTheConflictIsShown', async ({ page }) => {
  await open(page);
  await send(page, { data: '{"orderId":"ord_1001","amount":"99.00","currency":"EUR"}' });
  await sim(page).locator('[data-action="next"]').click();
  await expect(narration(page)).toHaveText('409: the same Idempotency-Key with different content.');
});

test('givenInputTheSimulatorDoesNotRun_whenSent_thenRefusedWithItsReasonAndNothingRuns', async ({ page }) => {
  await open(page);
  const cases: [{ eventType?: string; key?: string; data?: string }, RegExp][] = [
    [{ eventType: 'Order.Created' }, /refuses this event type\. An event type is at most 128 characters/],
    [{ eventType: 'order.created', key: 'has space' }, /takes 1 to 128 letters, digits/],
    [{ key: 'order-1001', data: '{"a":' }, /This is not JSON/],
    [{ data: '[1]' }, /as a JSON object/],
    [{ data: '{"a":1e2}' }, /numbers with an exponent, because it compares numbers as written/],
    [{ data: '{"\\ud800":1}' }, /a member name with an unpaired surrogate/],
    [{ data: '{"v":"\\ud800"}' }, /a string with an unpaired surrogate/],
    [{ data: '{"a":1,"a":2}' }, /a member name appears twice/],
    [{ data: `{"v":${'9'.repeat(1001)}}` }, /more than 1000 digits/],
    [{ data: `{"v":"${'x'.repeat(16_384)}"}` }, /up to 16 KiB/],
    [{ data: `{"a":${'['.repeat(8000)}${']'.repeat(8000)}}` }, /nested more than 32 levels deep/],
  ];
  for (const [values, reason] of cases) {
    expect(await send(page, values), JSON.stringify(values).slice(0, 60)).toMatch(reason);
    await expect(sim(page).locator('[data-sim-send-verdict]')).toHaveAttribute('data-state', 'refused');
    await expect(sim(page).locator('[data-sim-step]')).toHaveText('Step 5 of 5');
  }
});

test('givenADeadLetteredDelivery_whenYouRequestAReplay_thenCycleOneOpens', async ({ page }) => {
  await open(page, 3);
  const form = sim(page).locator('[data-sim-replay]');
  await form.locator('[name="delivery"]').selectOption({ label: 'Endpoint A, event 1' });
  await form.getByRole('button', { name: 'Request replay' }).click();
  await expect(narration(page)).toContainText('202: cycle 1 opens with a fresh attempt budget and the same webhook-id');
  await sim(page).locator('[data-action="next"]').click();
  await expect(narration(page)).toContainText('Attempt 2 to endpoint A: 400');
});

test('givenADeliveredDelivery_whenYouRequestAReplay_thenRefusedBecauseItIsNotDeadLettered', async ({ page }) => {
  await open(page);
  await sim(page).locator('[data-sim-replay]').getByRole('button', { name: 'Request replay' }).click();
  await expect(narration(page)).toContainText('409: only a dead-lettered delivery can be replayed.');
});

test('givenAReplayReasonTheSimulatorDoesNotRun_whenRequested_thenRefusedWithItsReason', async ({ page }) => {
  await open(page, 3);
  const form = sim(page).locator('[data-sim-replay]');
  for (const [reason, message] of [[' fixed', /white space at its start or end/], ['', /1 to 160 characters/]] as const) {
    await form.locator('[name="reason"]').fill(reason);
    await form.getByRole('button', { name: 'Request replay' }).click();
    await expect(form.locator('[data-sim-replay-verdict]')).toHaveText(message);
  }
  await form.locator('[name="reason"]').fill('😀'.repeat(161));
  await form.getByRole('button', { name: 'Request replay' }).click();
  await expect(form.locator('[data-sim-replay-verdict]')).toHaveText(/1 to 160 characters/);
  await form.locator('[name="reason"]').fill('😀'.repeat(160));
  await form.getByRole('button', { name: 'Request replay' }).click();
  await expect(narration(page)).toContainText('202: cycle 1 opens');
  await form.locator('[name="key"]').fill('has space');
  await form.locator('[name="reason"]').fill('fixed');
  await form.getByRole('button', { name: 'Request replay' }).click();
  await expect(form.locator('[data-sim-replay-verdict]')).toHaveText(/takes 1 to 128 letters/);
});

test('givenAOneLineField_whenEnterIsPressed_thenItsFormIsSent', async ({ page }) => {
  await open(page);
  await sim(page).locator('[data-sim-send] [name="eventType"]').press('Enter');
  await expect(sim(page).locator('[data-sim-send] [name="eventType"]')).toHaveValue('order.created');
  await expect(sim(page).locator('[data-sim-send-verdict]')).toContainText('Simulated below');
});

test('givenAScenarioWithADeadLetter_whenChosen_thenTheReplayFormPreselectsIt', async ({ page }) => {
  await open(page);
  await sim(page).locator('[data-sim-scenario]').selectOption('11');
  await expect(sim(page).locator('[data-sim-replay-delivery]')).toHaveValue('B:0');
  // Refused replay requests are drawn hollow, admitted ones filled.
  expect(await sim(page).locator('.replay-mark--refused').count()).toBeGreaterThan(0);
  expect(await sim(page).locator('.replay-mark:not(.replay-mark--refused)').count()).toBeGreaterThan(0);
});

// ==================== BOUNDARIES ====================

test('givenTheSimulator_whenUsed_thenNoRequestIsMadeAndNothingIsStored', async ({ page }) => {
  await open(page);
  const requests: string[] = [];
  page.on('request', (request) => requests.push(request.url()));
  const storage = await page.evaluate(() => JSON.stringify({ ...localStorage }));
  for (const index of [1, 6, 11]) await sim(page).locator('[data-sim-scenario]').selectOption(String(index));
  await send(page, { data: '{"orderId":"ord_2"}' });
  await sim(page).locator('[data-action="toggle"]').click();
  await sim(page).locator('[data-action="toggle"]').click();
  expect(requests).toEqual([]);
  expect(await page.evaluate(() => JSON.stringify({ ...localStorage }))).toBe(storage);
  expect(await page.evaluate(() => sessionStorage.length)).toBe(0);
});

test('givenTypedText_whenThePageIsLeft_thenTheFieldsAreCleared', async ({ page }) => {
  await open(page);
  await sim(page).locator('[name="data"]').fill('{"typed":true}');
  await page.evaluate(() => dispatchEvent(new PageTransitionEvent('pagehide')));
  await expect(sim(page).locator('[name="data"]')).toHaveValue('');
});

test('givenPlayground_whenLoaded_thenTheSimulatorScriptIsWithinItsBudget', async ({ page }, info) => {
  test.skip(info.project.name !== 'chromium', 'transfer sizes are measured in Chromium');
  // The simulator's own budget (pending decision 218): the engine it must reuse is about half of it.
  // The page's total stays under its 30 KB budget (site.spec.ts).
  const sizes: Promise<{ url: string; bytes: number }>[] = [];
  page.on('requestfinished', (request) => {
    if (request.resourceType() === 'script') sizes.push(request.sizes().then((entry) => ({ url: request.url(), bytes: entry.responseBodySize })));
  });
  await page.goto('/playground/', { waitUntil: 'networkidle' });
  const simulatorScript = (await Promise.all(sizes)).filter((entry) => /Simulator/.test(entry.url));
  expect(simulatorScript).toHaveLength(1);
  expect(simulatorScript[0]!.bytes).toBeLessThanOrEqual(15_000);
});

test('givenAnotherPage_whenLoaded_thenTheSimulatorScriptIsNotLoaded', async ({ page }) => {
  const scripts: string[] = [];
  page.on('request', (request) => {
    if (request.resourceType() === 'script') scripts.push(request.url());
  });
  for (const path of ['/', '/how-it-works/', '/faq/']) await page.goto(path, { waitUntil: 'networkidle' });
  expect(scripts.filter((url) => /Simulator/.test(url))).toEqual([]);
});

test.describe('without JavaScript', () => {
  test.use({ javaScriptEnabled: false });

  test('givenNoJavaScript_whenPlaygroundLoads_thenEveryScenarioIsDescribedAndNoSimulatorControlShows', async ({ page }) => {
    await page.goto('/playground/');
    await expect(page.locator('.pg__scenarios > li')).toHaveCount(12);
    for (const item of await page.locator('.pg__scenarios > li').all()) await expect(item).toBeVisible();
    await expect(sim(page)).toBeHidden();
    await expect(page.getByRole('button', { name: 'Send event' })).toBeHidden();
  });
});
