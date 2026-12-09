import assert from 'node:assert/strict';
import { describe, test } from 'node:test';

import { parseApiKeyName, parseProject, parseProjectName } from '#server/project-forms.ts';

// zod validation of the project and API-key forms (docs/FRONTEND_PLAN.md F.5 H; design E.9, E.11
// and E.12): the environment has no default, names are 1..120 and 1..80 code points after
// trimming, and a refused form keeps what the user typed.

function form(entries: Record<string, string>): FormData {
  const data = new FormData();
  for (const [name, value] of Object.entries(entries)) {
    data.set(name, value);
  }
  return data;
}

// ==================== PROJECT FORM TESTS ====================

describe('project form', () => {
  test('givenNameWithSurroundingSpaceAndEnvironment_whenParsed_thenTrimmedNameAndEnvironment', () => {
    // Given / When
    const parsed = parseProject(form({ name: '  checkout-api  ', environment: 'production' }));

    // Then
    assert.deepEqual(parsed, { ok: true, value: { name: 'checkout-api', environment: 'production' } });
  });

  const environments: ReadonlyArray<readonly [name: string, entries: Record<string, string>]> = [
    ['givenNoEnvironmentChosen_whenParsed_thenChooseAnEnvironmentError', { name: 'checkout-api', environment: '' }],
    ['givenEnvironmentFieldMissing_whenParsed_thenChooseAnEnvironmentError', { name: 'checkout-api' }],
    ['givenCraftedEnvironment_whenParsed_thenChooseAnEnvironmentError', { name: 'checkout-api', environment: 'qa' }],
    ['givenUpperCaseEnvironment_whenParsed_thenChooseAnEnvironmentError', { name: 'checkout-api', environment: 'Production' }],
  ];
  for (const [name, entries] of environments) {
    test(name, () => {
      // Given / When
      const parsed = parseProject(form(entries));

      // Then
      assert.deepEqual(parsed, {
        ok: false,
        state: { status: 'error', fieldErrors: { environment: 'Choose an environment.' }, values: { name: 'checkout-api', environment: entries['environment'] ?? '' } },
      });
    });
  }

  test('givenBlankNameAndNoEnvironment_whenParsed_thenBothFieldErrors', () => {
    // Given / When
    const parsed = parseProject(form({ name: '   ', environment: '' }));

    // Then
    assert.deepEqual(parsed.ok ? null : parsed.state.fieldErrors, { name: 'Enter a project name.', environment: 'Choose an environment.' });
  });

  const names: ReadonlyArray<readonly [name: string, value: string, expected: string | null]> = [
    ['givenNameOf120Characters_whenParsed_thenAccepted', 'a'.repeat(120), null],
    ['givenNameOf121Characters_whenParsed_thenTooLongError', 'a'.repeat(121), 'Use at most 120 characters.'],
    ['givenNameOf120AstralCharacters_whenParsed_thenAcceptedAsCodePoints', '🚀'.repeat(120), null],
    ['givenNameOf121AstralCharacters_whenParsed_thenTooLongError', '🚀'.repeat(121), 'Use at most 120 characters.'],
    ['givenNameWithLineBreak_whenParsed_thenControlCharacterError', 'checkout\napi', 'Remove line breaks and other control or formatting characters from the name.'],
    ['givenNameWithBidiOverride_whenParsed_thenFormatCharacterError', 'checkout\u202Eipa', 'Remove line breaks and other control or formatting characters from the name.'],
    ['givenNameWithZeroWidthJoiner_whenParsed_thenAccepted', 'क्\u200Dष', null],
  ];
  for (const [name, value, expected] of names) {
    test(name, () => {
      // Given / When
      const parsed = parseProject(form({ name: value, environment: 'staging' }));

      // Then
      assert.deepEqual(parsed.ok ? null : parsed.state.fieldErrors?.['name'], expected);
    });
  }

  test('givenRenameWithValidName_whenParsed_thenTrimmedName', () => {
    // Given / When
    const parsed = parseProjectName(form({ name: ' checkout ', environment: 'production' }));

    // Then: the environment of a rename is ignored (it never changes)
    assert.deepEqual(parsed, { ok: true, value: 'checkout' });
  });

  test('givenRenameWithBlankName_whenParsed_thenFieldErrorAndValueKept', () => {
    // Given / When
    const parsed = parseProjectName(form({ name: ' ' }));

    // Then
    assert.deepEqual(parsed, { ok: false, state: { status: 'error', fieldErrors: { name: 'Enter a project name.' }, values: { name: ' ' } } });
  });
});

// ==================== API KEY FORM TESTS ====================

describe('API key form', () => {
  const names: ReadonlyArray<readonly [name: string, value: string, expected: string | null]> = [
    ['givenKeyNameOf80Characters_whenParsed_thenAccepted', 'k'.repeat(80), null],
    ['givenKeyNameOver80Characters_whenParsed_thenTooLongError', 'k'.repeat(81), 'Use at most 80 characters.'],
    ['givenBlankKeyName_whenParsed_thenEnterANameError', '  ', 'Enter a key name.'],
    ['givenKeyNameWithTab_whenParsed_thenControlCharacterError', 'orders\tservice', 'Remove line breaks and other control or formatting characters from the name.'],
  ];
  for (const [name, value, expected] of names) {
    test(name, () => {
      // Given / When
      const parsed = parseApiKeyName(form({ name: value }));

      // Then
      assert.deepEqual(parsed.ok ? null : parsed.state.fieldErrors?.['name'], expected);
      assert.deepEqual(parsed.ok ? parsed.value : parsed.state.values, parsed.ok ? value.trim() : { name: value });
    });
  }

  test('givenMissingNameField_whenParsed_thenEnterANameError', () => {
    // Given / When
    const parsed = parseApiKeyName(new FormData());

    // Then
    assert.deepEqual(parsed.ok ? null : parsed.state.fieldErrors, { name: 'Enter a key name.' });
  });
});
