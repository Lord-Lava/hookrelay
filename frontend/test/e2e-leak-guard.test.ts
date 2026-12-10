import assert from 'node:assert/strict';
import { readdirSync, readFileSync } from 'node:fs';
import { describe, test } from 'node:test';
import { fileURLToPath } from 'node:url';

import { secretPrintingMatchers } from './support/leak-guard.ts';

// The e2e suite's failure messages (F.7 tests review T9): a matcher such as
// `expect(log).not.toMatch(JWT_PATTERN)` or a locator such as `filter({ hasText: secret })` prints
// the value it looked at when it fails, so a token or secret would reach the run's output. The
// suite asserts on such values through e2e/leak-safe.ts instead; this guard keeps it that way.

const E2E = fileURLToPath(new URL('../e2e/', import.meta.url));

// ==================== GUARD TESTS ====================

describe('e2e failure messages', () => {
  test('givenE2eSources_whenScanned_thenNoMatcherPrintsASecret', () => {
    // Given
    const sources = readdirSync(E2E).filter((file) => file.endsWith('.ts'));

    // When
    const found = sources.flatMap((file) => secretPrintingMatchers(readFileSync(`${E2E}${file}`, 'utf8')).map((line) => `${file}:${line}`));

    // Then
    assert.ok(sources.length > 10, 'no e2e sources found');
    assert.deepEqual(found, []);
  });

  const leaky: ReadonlyArray<readonly [name: string, source: string]> = [
    ['givenNotToMatchOnLog_whenScanned_thenFound', '  expect(log).not.toMatch(JWT_PATTERN);'],
    ['givenToMatchOnToken_whenScanned_thenFound', "  expect(idToken).toMatch(new RegExp('x'));"],
    ['givenNotToContainSecretOnStorage_whenScanned_thenFound', '  expect(storage).not.toContain(secret);'],
    ['givenHasTextSecretLocator_whenScanned_thenFound', "  await expect(page.getByRole('status').filter({ hasText: token })).toHaveCount(0);"],
    ['givenGetByTextSecret_whenScanned_thenFound', '  await expect(page.getByText(secret)).toHaveCount(0);'],
    ['givenNotToBeSecret_whenScanned_thenFound', '  expect(second).not.toBe(secret);'],
    ['givenNotToHaveTextShown_whenScanned_thenFound', '  await expect(oneTimeSecret(page)).not.toHaveText(shown);'],
    ['givenZeroCountOfLeafElements_whenScanned_thenFound', "  await expectShownExactly(page, secret, 0, 'the page');"],
    ['givenRecorderOfFocusedText_whenScanned_thenFound', "    document.addEventListener('focusin', (event) => focused.push(event.target instanceof HTMLElement ? event.target.innerText : ''));"],
    ['givenRecorderOfTextContent_whenScanned_thenFound', '    seen.push(element.textContent ?? \'\');'],
  ];
  for (const [name, source] of leaky) {
    test(name, () => {
      // Given / When / Then
      assert.deepEqual(secretPrintingMatchers(source), [1]);
    });
  }

  test('givenLeakSafeAssertions_whenScanned_thenNothingFound', () => {
    // Given
    const source = ["  expectNoMatch(log, JWT_PATTERN, 'Caddy\\'s log');", "  expect(second !== secret, 'same').toBe(true);", "  await expect(row).toContainText('Active');"].join('\n');

    // When / Then
    assert.deepEqual(secretPrintingMatchers(source), []);
  });
});
