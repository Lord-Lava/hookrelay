// The signature lab on /playground/ (plan 10.3; maintainer authorisation of 2026-12-15, section 12):
// verification of the published vectors in the browser with WebCrypto, each change of the request
// failing for its contract reason, reset, keyboard operation, both themes, reduced motion, phone
// layouts including 320 px with 200 % text, no request, storage or URL change from any interaction,
// the static explanation without JavaScript, and the lab's code loaded on its page only.
import AxeBuilder from '@axe-core/playwright';
import { expect, test, type Locator, type Page } from '@playwright/test';
import { contractFile } from '../src/content/contract.ts';
import { vectorA, vectorB } from '../src/content/vectors.ts';

const PAGE = '/playground/';
const ORIGIN = 'http://127.0.0.1:4323/';
// The published vectors, read from the contract snapshot (no secret-shaped literal in the source).
const A = vectorA();
const B = vectorB();
const VECTOR_TIME = Number(A.timestamp);
const PUBLISHED_SIGNATURES = new Set([...contractFile('docs/receiving-webhooks.md').matchAll(/`(v1,[A-Za-z0-9+/=]+)`/g)].map((match) => match[1]));
const AXE_TAGS = ['wcag2a', 'wcag2aa', 'wcag21a', 'wcag21aa', 'wcag22aa'];
/** The verifier's budget of plan 10.4 (compressed bytes as served). */
const LAB_JS_BUDGET = 6_000;

async function openLab(page: Page): Promise<Locator> {
  await page.goto(PAGE, { waitUntil: 'networkidle' });
  const lab = page.locator('signature-lab');
  await expect(lab.locator('[data-lab-instrument]')).toBeVisible();
  await expect(lab.locator('[data-lab-verdict]')).toHaveAttribute('data-state', /accepted|rejected/);
  return lab;
}

const field = (lab: Locator, name: 'secret' | 'id' | 'timestamp' | 'signature' | 'body'): Locator => lab.locator(`[data-field="${name}"]`);
const check = (lab: Locator, name: 'timestamp' | 'secret' | 'signature'): Locator => lab.locator(`[data-check="${name}"]`);
const verdict = (lab: Locator): Locator => lab.locator('[data-lab-verdict]');

async function expectAccepted(lab: Locator): Promise<void> {
  await expect(verdict(lab)).toHaveAttribute('data-state', 'accepted');
  await expect(verdict(lab)).toContainText('Accepted');
  for (const name of ['timestamp', 'secret', 'signature'] as const) await expect(check(lab, name)).toHaveAttribute('data-state', 'pass');
}

async function fieldValues(lab: Locator): Promise<string[]> {
  return Promise.all((['secret', 'id', 'timestamp', 'signature', 'body'] as const).map((name) => field(lab, name).inputValue()));
}

// ==================== VERIFICATION ====================

test.describe('signature lab: verification', () => {
  test('givenLab_whenLoaded_thenVectorAAcceptedWithItsComputedSignatureAndSignedContent', async ({ page }) => {
    const lab = await openLab(page);
    await expectAccepted(lab);
    await expect(lab.getByRole('radio', { name: 'Vector A', exact: true })).toBeChecked();
    expect(await fieldValues(lab)).toEqual([A.secret, A.id, A.timestamp, A.signature, A.body]);
    await expect(lab.locator('[data-out="computed"]')).toHaveText(A.signature);
    await expect(lab.locator('[data-out="signed"]')).toHaveText(`${A.id}.${A.timestamp}.${A.body}`);
    await expect(lab.locator('[data-out="signed-bytes"]')).toHaveText(String(`${A.id}.${A.timestamp}.${A.body}`.length));
    await expect(lab.locator('[data-out="body-bytes"]')).toHaveText(String(A.body.length));
  });

  for (const name of ['Vector A', 'Vector B', 'Vector A, key K2', 'Vector A, legacy spelling of K1', 'Vector A, legacy spelling of K2']) {
    test(`givenPreset_${name.replaceAll(/\W+/g, '')}_whenLoaded_thenAcceptedWithAPublishedSignature`, async ({ page }) => {
      const lab = await openLab(page);
      await lab.getByRole('radio', { name, exact: true }).check();
      await expectAccepted(lab);
      const signature = await field(lab, 'signature').inputValue();
      expect(PUBLISHED_SIGNATURES.has(signature), signature).toBe(true);
      await expect(lab.locator('[data-out="computed"]')).toHaveText(signature);
      if (name === 'Vector B') expect([await field(lab, 'body').inputValue(), signature]).toEqual([B.body, B.signature]);
    });
  }

  test('givenBodyChangedByOneByte_whenVerified_thenRejectedBecauseNoV1SignatureMatches', async ({ page }) => {
    const lab = await openLab(page);
    await lab.getByRole('button', { name: 'Change one byte of the body' }).click();
    await expect(verdict(lab)).toHaveAttribute('data-state', 'rejected');
    await expect(check(lab, 'signature')).toHaveAttribute('data-state', 'fail');
    await expect(check(lab, 'signature')).toContainText('No v1 signature matches');
    await expect(check(lab, 'timestamp')).toHaveAttribute('data-state', 'pass');
    await expect(lab.locator('[data-why="mismatch"]')).toBeVisible();
    await expect(lab.locator('[data-edited-for="body"]')).toBeVisible();
    await expect(lab.locator('[data-edited-for="secret"]')).toBeHidden();
  });

  test('givenBodyTypedIntoWithTheKeyboard_whenVerified_thenRejectedAndRestoringTheByteAcceptsAgain', async ({ page }) => {
    const lab = await openLab(page);
    await field(lab, 'body').focus();
    await page.keyboard.press('End');
    await page.keyboard.type(' ');
    await expect(verdict(lab)).toHaveAttribute('data-state', 'rejected');
    await expect(lab.locator('[data-out="body-bytes"]')).toHaveText('39');
    await page.keyboard.press('Backspace');
    await expectAccepted(lab);
    await expect(lab.locator('[data-edited-for="body"]')).toBeHidden();
  });

  test('givenPrettyPrintedBody_whenVerified_thenSameJsonDifferentBytesExplained', async ({ page }) => {
    const lab = await openLab(page);
    await lab.getByRole('button', { name: 'Pretty-print the body' }).click();
    await expect(verdict(lab)).toHaveAttribute('data-state', 'rejected');
    await expect(lab.locator('[data-why="same-json"]')).toBeVisible();
  });

  test('givenSignatureChanged_whenVerified_thenRejectedBecauseNoV1SignatureMatches', async ({ page }) => {
    const lab = await openLab(page);
    await lab.getByRole('button', { name: 'Change the signature' }).click();
    await expect(check(lab, 'signature')).toHaveAttribute('data-state', 'fail');
    await expect(lab.locator('[data-why="mismatch"]')).toBeVisible();
    // The header's v1 item is shown next to the computed signature, marked as differing.
    await expect(lab.locator('[data-out="items"] li')).toHaveCount(1);
    await expect(lab.locator('[data-out="items"] li')).toHaveAttribute('data-state', 'fail');
    await expect(lab.locator('[data-out="items"] li')).toContainText(await field(lab, 'signature').inputValue());
    await expect(lab.locator('[data-edited-for="signature"]')).toBeVisible();
  });

  test('givenWebhookIdChanged_whenVerified_thenRejectedBecauseTheSignedContentChanged', async ({ page }) => {
    const lab = await openLab(page);
    await lab.getByRole('button', { name: 'Change the webhook-id' }).click();
    await expect(check(lab, 'signature')).toHaveAttribute('data-state', 'fail');
    await expect(check(lab, 'timestamp')).toHaveAttribute('data-state', 'pass');
    await expect(lab.locator('[data-edited-for="id"]')).toBeVisible();
  });

  test('givenTimestampMovedLater_whenVerified_thenOutsideTheToleranceAndNoV1SignatureMatches', async ({ page }) => {
    const lab = await openLab(page);
    await lab.getByRole('button', { name: 'Move the timestamp 301 seconds later' }).click();
    await expect(field(lab, 'timestamp')).toHaveValue(String(VECTOR_TIME + 301));
    await expect(check(lab, 'timestamp')).toHaveAttribute('data-state', 'fail');
    await expect(check(lab, 'timestamp')).toContainText('Outside the tolerance');
    await expect(check(lab, 'signature')).toHaveAttribute('data-state', 'fail');
    await expect(lab.locator('[data-why="outside"]')).toBeVisible();
    await expect(lab.locator('[data-out="skew"]')).toHaveText('301');
  });

  test('givenDeviceClock_whenVectorAChecked_thenOutsideTheToleranceWhileTheSignatureMatches', async ({ page }) => {
    await page.clock.setFixedTime(new Date((VECTOR_TIME + 86_400) * 1000));
    const lab = await openLab(page);
    await lab.getByRole('radio', { name: 'this device’s clock' }).check();
    await expect(check(lab, 'timestamp')).toHaveAttribute('data-state', 'fail');
    await expect(check(lab, 'signature')).toHaveAttribute('data-state', 'pass');
    await expect(verdict(lab)).toHaveAttribute('data-state', 'rejected');
    await expect(lab.locator('[data-out="skew"]')).toHaveText('-86400');
    await expect(lab.locator('[data-why="device-clock"]')).toBeVisible();
    await lab.getByRole('button', { name: 'Move the timestamp 301 seconds later' }).click();
    await expect(lab.locator('[data-why="device-clock"]')).toBeHidden();
    await lab.getByRole('button', { name: 'Reset' }).click();
    await lab.getByRole('radio', { name: 'the vectors’ time' }).check();
    await expectAccepted(lab);
  });

  test('givenMalformedSecret_whenTyped_thenSecretRejectedAndNoSignatureComputed', async ({ page }) => {
    const lab = await openLab(page);
    await field(lab, 'secret').fill(A.secret.slice(0, 20));
    await expect(check(lab, 'secret')).toHaveAttribute('data-state', 'fail');
    await expect(check(lab, 'signature')).toHaveAttribute('data-state', 'skip');
    await expect(lab.locator('[data-why="secret"]')).toBeVisible();
    await expect(lab.locator('[data-out="computed"]')).toHaveText('');
  });

  test('givenHeaderWithoutV1Item_whenTyped_thenNoV1ItemReported', async ({ page }) => {
    const lab = await openLab(page);
    await field(lab, 'signature').fill(A.signature.replace('v1,', 'v2,'));
    await expect(check(lab, 'signature')).toContainText('No v1 item in the header');
    await expect(lab.locator('[data-why="no-v1-item"]')).toBeVisible();
  });

  test('givenTimestampWithNonDigits_whenTyped_thenNotANumberOfSeconds', async ({ page }) => {
    const lab = await openLab(page);
    await field(lab, 'timestamp').fill(`+${A.timestamp}`);
    await expect(check(lab, 'timestamp')).toContainText('Not a number of seconds');
    await expect(lab.locator('[data-why="malformed-timestamp"]')).toBeVisible();
  });

  test('givenSeveralChanges_whenReset_thenVectorAAndTheVectorsTimeRestoredAndAccepted', async ({ page }) => {
    const lab = await openLab(page);
    const initial = await fieldValues(lab);
    await lab.getByRole('radio', { name: 'Vector B', exact: true }).check();
    await lab.getByRole('button', { name: 'Change one byte of the body' }).click();
    await lab.getByRole('button', { name: 'Change the signature' }).click();
    await lab.getByRole('radio', { name: 'this device’s clock' }).check();
    await field(lab, 'secret').fill(A.secret.slice(1));
    await lab.getByRole('button', { name: 'Reset' }).click();
    expect(await fieldValues(lab)).toEqual(initial);
    await expect(lab.getByRole('radio', { name: 'Vector A', exact: true })).toBeChecked();
    await expect(lab.getByRole('radio', { name: 'the vectors’ time' })).toBeChecked();
    await expectAccepted(lab);
    await expect(lab.locator('[data-edited-for]:visible')).toHaveCount(0);
  });
});

// ==================== ACCESSIBILITY ====================

test.describe('signature lab: accessibility', () => {
  test('givenKeyboardOnly_whenOperatingTheLab_thenPresetsChangesAndResetWork', async ({ page }) => {
    const lab = await openLab(page);
    await lab.getByRole('radio', { name: 'Vector A', exact: true }).focus();
    await page.keyboard.press('ArrowRight');
    await expect(lab.getByRole('radio', { name: 'Vector B', exact: true })).toBeChecked();
    await expect(field(lab, 'body')).toHaveValue(B.body);
    await expectAccepted(lab);
    await lab.getByRole('button', { name: 'Change one byte of the body' }).focus();
    await page.keyboard.press('Enter');
    await expect(verdict(lab)).toHaveAttribute('data-state', 'rejected');
    await lab.getByRole('button', { name: 'Reset' }).focus();
    await page.keyboard.press('Space');
    await expectAccepted(lab);
    await expect(lab.getByRole('button', { name: 'Reset' })).toBeFocused();
  });

  test('givenKeyboard_whenTabbingThroughTheLab_thenFocusFollowsTheDeckThenTheFields', async ({ page, browserName }) => {
    test.skip(browserName === 'webkit', 'WebKit moves focus with Tab only to text fields unless the system setting is on (decision 132 records the manual check)');
    const lab = await openLab(page);
    await lab.getByRole('radio', { name: 'Vector A', exact: true }).focus();
    const order: string[] = [];
    for (let index = 0; index < 13; index += 1) {
      await page.keyboard.press('Tab');
      order.push(await page.evaluate(() => {
        const element = document.activeElement as HTMLElement | null;
        return element?.dataset.field ?? element?.dataset.tamper ?? element?.dataset.clock ?? (element?.hasAttribute('data-reset') ? 'reset' : element?.tagName ?? '');
      }));
    }
    expect(order).toEqual(['byte', 'pretty', 'signature', 'id', 'timestamp', 'vector', 'reset', 'id', 'timestamp', 'signature', 'body', 'secret', 'BUTTON']);
  });

  test('givenInstrument_whenInspected_thenExactlyOneStatusRegionAndNoOutputElement', async ({ page }) => {
    const lab = await openLab(page);
    await expect(lab.locator('[data-lab-instrument] [role="status"], [data-lab-instrument] [aria-live], [data-lab-instrument] output')).toHaveCount(1);
  });

  // The announcement delays run on the page's controlled clock, not on wall-clock sleeps.
  test('givenFirstLoad_whenVerified_thenNothingIsAnnounced', async ({ page }) => {
    await page.clock.install();
    const lab = await openLab(page);
    await page.clock.runFor(5_000);
    await expect(lab.locator('[data-announce]')).toHaveText('');
  });

  test('givenTyping_whenItPauses_thenTheResultIsAnnouncedOnlyAfterThePause', async ({ page }) => {
    await page.clock.install();
    const lab = await openLab(page);
    await field(lab, 'body').focus();
    await page.keyboard.press('End');
    await page.keyboard.type('x');
    await expect(verdict(lab)).toHaveAttribute('data-state', 'rejected');
    await page.clock.runFor(300);
    await expect(lab.locator('[data-announce]')).toHaveText('');
    await page.clock.runFor(400);
    await expect(lab.locator('[data-announce]')).toHaveText(/Rejected.*No v1 signature matches/);
  });

  test('givenSameResultTwice_whenButtonsPressed_thenEachPressIsAnnounced', async ({ page }) => {
    const lab = await openLab(page);
    const region = lab.locator('[data-announce]');
    await lab.getByRole('button', { name: 'Change the signature' }).click();
    await expect(region).toHaveText(/Rejected/);
    // Record every text the region takes: the same verdict again must still be a change.
    await region.evaluate((element) => {
      const seen: string[] = [];
      (window as unknown as { seen: string[] }).seen = seen;
      new MutationObserver(() => seen.push(element.textContent ?? '')).observe(element, { childList: true, characterData: true, subtree: true });
    });
    await lab.getByRole('button', { name: 'Change one byte of the body' }).click();
    await expect.poll(() => page.evaluate(() => (window as unknown as { seen: string[] }).seen)).toEqual(['', expect.stringMatching(/^Rejected/)]);
  });

  test('givenVerdictChange_whenAnnounced_thenTheStatusRegionSaysTheVerdictAndTheReasonInWords', async ({ page }) => {
    const lab = await openLab(page);
    const status = lab.locator('[data-announce]');
    await lab.getByRole('button', { name: 'Change the signature' }).click();
    await expect(status).toHaveText(/Rejected.*No v1 signature matches/);
    await lab.getByRole('button', { name: 'Reset' }).click();
    await expect(status).toHaveText(/Accepted/);
  });

  for (const theme of ['dark', 'light'] as const) {
    test(`givenTheme_${theme}_whenAcceptedAndRejected_thenNoSeriousAxeViolationAndStatusNotByColourAlone`, async ({ page }) => {
      await page.addInitScript((value) => window.localStorage.setItem('hr-theme', value), theme);
      const lab = await openLab(page);
      const scan = async (): Promise<string[]> => {
        const results = await new AxeBuilder({ page }).include('signature-lab').withTags(AXE_TAGS).analyze();
        return results.violations.filter((violation) => violation.impact === 'serious' || violation.impact === 'critical')
          .map((violation) => `${violation.id}: ${violation.nodes.map((node) => node.target.join(' ')).join(', ')}`);
      };
      expect(await scan()).toEqual([]);
      const passGlyph = await check(lab, 'signature').locator('svg:visible').getAttribute('data-glyph');
      await lab.getByRole('button', { name: 'Change the signature' }).click();
      await expect(verdict(lab)).toHaveAttribute('data-state', 'rejected');
      expect(await scan()).toEqual([]);
      // A different shape and a different word, not only a different colour.
      const failGlyph = await check(lab, 'signature').locator('svg:visible').getAttribute('data-glyph');
      expect([passGlyph, failGlyph]).toEqual(['pass', 'fail']);
      await expect(verdict(lab).locator('svg:visible')).toHaveAttribute('data-glyph', 'fail');
      await expect(verdict(lab)).toContainText('Rejected');
    });
  }

  test('givenReducedMotion_whenTheVerdictChanges_thenNothingAnimates', async ({ page }) => {
    await page.emulateMedia({ reducedMotion: 'reduce' });
    const lab = await openLab(page);
    await lab.getByRole('button', { name: 'Change the signature' }).click();
    await expect(verdict(lab)).toHaveAttribute('data-state', 'rejected');
    const running = await lab.evaluate((element) => element.getAnimations({ subtree: true }).map((animation) => animation.constructor.name));
    expect(running).toEqual([]);
    const durations = await lab.evaluate((element) => [...element.querySelectorAll('*')]
      .map((node) => getComputedStyle(node).transitionDuration).filter((value) => value.split(',').some((part) => Number.parseFloat(part) > 0)));
    expect(durations).toEqual([]);
  });

  test('givenPagePause_whenTheVerdictChanges_thenNothingAnimates', async ({ page }) => {
    // Decision 201: the page-level "Pause animations" zeroes the duration tokens the verdict uses.
    const lab = await openLab(page);
    // A visitor's click (Playwright's own click scrolls the page to the sticky header).
    const box = (await page.locator('.header__motion button').boundingBox())!;
    await page.mouse.click(box.x + box.width / 2, box.y + box.height / 2);
    await expect(page.locator('.header__motion button')).toHaveAttribute('aria-pressed', 'true');
    await lab.getByRole('button', { name: 'Change the signature' }).click();
    await expect(verdict(lab)).toHaveAttribute('data-state', 'rejected');
    expect(await lab.evaluate((element) => element.getAnimations({ subtree: true }).length)).toBe(0);
    const durations = await lab.evaluate((element) => [...element.querySelectorAll('*')]
      .map((node) => getComputedStyle(node).transitionDuration).filter((value) => value.split(',').some((part) => Number.parseFloat(part) > 0)));
    expect(durations).toEqual([]);
  });

  for (const width of [320, 375, 390, 768, 1024, 1440]) {
    test(`givenWidth_${width}_whenLaidOut_thenTheLabFitsWithoutClippingOrSidewaysScrolling`, async ({ page }) => {
      await page.setViewportSize({ width, height: 900 });
      const lab = await openLab(page);
      expect(await labLayoutProblems(lab)).toEqual([]);
    });
  }

  for (const width of [320, 390, 640, 1280]) {
    test(`givenTextEnlargedTo200Percent_at_${width}_whenLaidOut_thenTheLabFitsWithoutClippingOrSidewaysScrolling`, async ({ page }) => {
      await page.setViewportSize({ width, height: 800 });
      const lab = await openLab(page);
      await page.evaluate(() => { document.documentElement.style.fontSize = '200%'; });
      await lab.getByRole('button', { name: 'Change one byte of the body' }).click();
      expect(await labLayoutProblems(lab)).toEqual([]);
    });
  }
});

/**
 * The lab's own layout faults: an element inside it that clips its content (overflow hidden or clip
 * with wider or taller content), a field whose text is wider than the field, or the lab wider than
 * its column. Listings scroll sideways on purpose and are excluded.
 */
async function labLayoutProblems(lab: Locator): Promise<string[]> {
  return lab.evaluate((root) => {
    const problems: string[] = [];
    const describe = (element: Element): string => `${element.tagName.toLowerCase()}.${element.className}`;
    if (root.scrollWidth > root.clientWidth + 1) problems.push(`the lab is ${root.scrollWidth - root.clientWidth}px wider than its box`);
    const parent = root.parentElement!;
    if (root.getBoundingClientRect().right > parent.getBoundingClientRect().right + 1) problems.push('the lab extends past its column');
    for (const element of root.querySelectorAll('*')) {
      if (element.closest('pre, .visually-hidden') || element.closest('[hidden]')) continue;
      const style = getComputedStyle(element);
      if (style.display === 'none') continue;
      const sideways = /(hidden|clip)/.test(style.overflowX) && element.scrollWidth > element.clientWidth + 1;
      const downwards = /(hidden|clip)/.test(style.overflowY) && element.scrollHeight > element.clientHeight + 1;
      const fieldOverflow = (element instanceof HTMLInputElement || element instanceof HTMLTextAreaElement) && element.scrollWidth > element.clientWidth + 1;
      if (sideways || downwards || fieldOverflow) problems.push(describe(element));
    }
    return problems;
  });
}

// ==================== PRIVACY AND LOADING ====================

test.describe('signature lab: privacy and loading', () => {
  test('givenLabInteraction_whenObserved_thenNoRequestNoStorageNoCookieAndNoUrlChange', async ({ page, context }) => {
    const lab = await openLab(page);
    const requests: string[] = [];
    page.on('request', (request) => requests.push(request.url()));
    const storageBefore = await page.evaluate(() => ({ local: { ...localStorage }, session: { ...sessionStorage } }));
    const url = page.url();
    for (const name of ['Vector B', 'Vector A, key K2', 'Vector A, legacy spelling of K1']) await lab.getByRole('radio', { name, exact: true }).check();
    for (const name of ['Change one byte of the body', 'Pretty-print the body', 'Change the signature', 'Change the webhook-id', 'Move the timestamp 301 seconds later']) {
      await lab.getByRole('button', { name }).click();
    }
    await field(lab, 'secret').fill(A.secret);
    await field(lab, 'body').fill('{"typed":"by the visitor"}');
    await lab.getByRole('radio', { name: 'this device’s clock' }).check();
    await lab.getByRole('button', { name: 'Reset' }).click();
    await expectAccepted(lab);
    expect(requests).toEqual([]);
    expect(await page.evaluate(() => ({ local: { ...localStorage }, session: { ...sessionStorage } }))).toEqual(storageBefore);
    expect(await context.cookies()).toEqual([]);
    expect(page.url()).toBe(url);
    expect(Object.keys(storageBefore.local).every((key) => key === 'hr-theme')).toBe(true);
  });

  test('givenTypedValues_whenThePageIsHidden_thenEveryFieldIsCleared', async ({ page }) => {
    const lab = await openLab(page);
    await field(lab, 'body').fill('{"typed":"by the visitor"}');
    await page.evaluate(() => window.dispatchEvent(new PageTransitionEvent('pagehide', { persisted: true })));
    expect(await fieldValues(lab)).toEqual(['', '', '', '', '']);
    for (const name of ['signed', 'computed', 'items', 'skew', 'body-bytes', 'signed-bytes']) await expect(lab.locator(`[data-out="${name}"]`)).toHaveText('');
    await expect(lab.locator('[data-announce]')).toHaveText('');
    await page.evaluate(() => window.dispatchEvent(new PageTransitionEvent('pageshow', { persisted: true })));
    await expectAccepted(lab);
  });

  test('givenLabFields_whenInspected_thenNoAutocompleteSpellcheckOrFormSubmission', async ({ page }) => {
    const lab = await openLab(page);
    for (const name of ['secret', 'id', 'timestamp', 'signature', 'body'] as const) {
      await expect(field(lab, name)).toHaveAttribute('autocomplete', 'off');
      await expect(field(lab, name)).toHaveAttribute('spellcheck', 'false');
      expect(await field(lab, name).evaluate((element) => (element as HTMLInputElement).form)).toBeNull();
    }
    await expect(lab.locator('form')).toHaveCount(0);
  });

  test('givenNoJavaScript_whenPlaygroundLoaded_thenTheMethodIsExplainedAndNoLabControlIsShown', async ({ browser }) => {
    const context = await browser.newContext({ javaScriptEnabled: false });
    const page = await context.newPage();
    await page.goto(PAGE);
    const lab = page.locator('signature-lab');
    await expect(lab.locator('[data-lab-method]')).toBeVisible();
    await expect(lab.locator('[data-lab-method]')).toContainText('webhook-id + "." + webhook-timestamp + "." + rawBody');
    await expect(lab.locator('[data-lab-method]')).toContainText('more than 300 seconds');
    await expect(lab.locator('[data-lab-instrument]')).toBeHidden();
    await expect(lab.getByRole('button')).toHaveCount(0);
    await expect(lab.locator('[data-lab-live]').first()).toBeHidden();
    await expect(lab.getByRole('textbox')).toHaveCount(0);
    await context.close();
  });

  test('givenNoWebCrypto_whenPlaygroundLoaded_thenTheLabSaysSoAndShowsNoControl', async ({ page }) => {
    await page.addInitScript(() => { Object.defineProperty(globalThis.crypto, 'subtle', { value: undefined }); });
    await page.goto(PAGE, { waitUntil: 'networkidle' });
    const lab = page.locator('signature-lab');
    await expect(lab.locator('[data-lab-unsupported]')).toBeVisible();
    await expect(lab.locator('[data-lab-instrument]')).toBeHidden();
    await expect(lab.locator('[data-lab-method]')).toBeVisible();
  });

  test('givenSingleLineField_whenEnterPressed_thenNoLineBreakIsAdded', async ({ page }) => {
    const lab = await openLab(page);
    await field(lab, 'id').focus();
    await page.keyboard.press('Enter');
    await expectAccepted(lab);
    await expect(field(lab, 'id')).toHaveValue(A.id);
  });

  test('givenOtherPages_whenLoaded_thenTheLabIsNeitherDefinedNorLoaded', async ({ page }) => {
    for (const path of ['/', '/how-it-works/', '/security/', '/faq/']) {
      await page.goto(path, { waitUntil: 'networkidle' });
      expect(await page.evaluate(() => customElements.get('signature-lab') === undefined), path).toBe(true);
    }
  });

  test('givenPlayground_whenLoaded_thenTheLabCodeIsWithinItsBudget', async ({ page }, info) => {
    test.skip(info.project.name !== 'chromium', 'transfer sizes are measured in Chromium');
    const pending: Promise<{ url: string; bytes: number }>[] = [];
    page.on('requestfinished', (request) => {
      if (request.resourceType() === 'script') pending.push(request.sizes().then((sizes) => ({ url: request.url(), bytes: sizes.responseBodySize })));
    });
    await page.goto(PAGE, { waitUntil: 'networkidle' });
    const scripts = await Promise.all(pending);
    const elsewhere = new Set<string>();
    for (const path of ['/', '/how-it-works/', '/security/']) {
      const other = await page.context().newPage();
      other.on('request', (request) => { if (request.resourceType() === 'script') elsewhere.add(request.url()); });
      await other.goto(path, { waitUntil: 'networkidle' });
      await other.close();
    }
    // The lab's own scripts: not the delivery simulator's, which has its own budget (playground.spec.ts).
    const own = scripts.filter((entry) => entry.url.startsWith(ORIGIN) && !elsewhere.has(entry.url) && !/copy-button|tab-set/i.test(entry.url) && !/Simulator/.test(entry.url));
    expect(own.length).toBeGreaterThan(0);
    expect(own.reduce((sum, entry) => sum + entry.bytes, 0)).toBeLessThanOrEqual(LAB_JS_BUDGET);
  });
});
