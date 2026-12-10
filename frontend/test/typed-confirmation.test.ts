import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { describe, test } from 'node:test';

// The typed confirmation's field (docs/design/dashboard.md D.11; F.7 UI review U2 and U3), read
// from the components' source: what must be typed exactly is neither capitalised nor corrected by a
// phone keyboard, and the organization's name is its own element, its spaces kept, so a name such as
// "Acme  Payments" or "Acme, Inc." can be read exactly. The e2e journeys check the rendered page.

function source(file: string): string {
  return readFileSync(new URL(`../src/components/${file}`, import.meta.url), 'utf8');
}

// ==================== FIELD ATTRIBUTE TESTS ====================

describe('typed confirmation field', () => {
  test('givenTypedConfirmation_whenRendered_thenNoAutomaticCapitalsOrCorrections', () => {
    // Given
    const confirmation = source('TypedConfirmation/TypedConfirmation.tsx');
    const field = source('Field/Field.tsx');

    // When / Then: the confirmation asks for both, and the text field passes both to its input
    assert.match(confirmation, /autoCapitalize="none"/);
    assert.match(confirmation, /autoCorrect="off"/);
    assert.match(field, /autoCapitalize=\{autoCapitalize\}/);
    assert.match(field, /autoCorrect=\{autoCorrect\}/);
  });

  test('givenOrganizationName_whenLabelled_thenNameInItsOwnElementWithItsSpacesKept', () => {
    // Given
    const form = source('DeactivateOrganizationForm/DeactivateOrganizationForm.tsx');
    const styles = source('DeactivateOrganizationForm/DeactivateOrganizationForm.module.css');

    // When
    const rule = /\.name \{([^}]*)\}/.exec(styles)?.[1] ?? '';

    // Then: the name is an element of the label, not interpolated into its sentence
    assert.match(form, /<span className=\{styles\['name'\]\}>\{organizationName\}<\/span>/);
    assert.doesNotMatch(form, /`Type the organization name, \$\{organizationName\}/);
    assert.match(rule, /white-space: pre-wrap;/);
    assert.match(rule, /font-family: var\(--hr-font-mono\);/);
    assert.match(rule, /overflow-wrap: anywhere;/);
  });
});
