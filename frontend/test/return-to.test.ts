import assert from 'node:assert/strict';
import { describe, test } from 'node:test';

import { DEFAULT_RETURN_TO, validateReturnTo } from '#server/security/return-to.ts';

// The returnTo algorithm of docs/FRONTEND_PLAN.md section 5.4 (open-redirect defence).

const ORIGIN = 'https://app.example.in';
const PROJECT = '0b6f1c8e-6a52-4c39-9a1e-3d0f6c2b7a41';

// ==================== VALIDATION TESTS ====================

describe('returnTo', () => {
  const refused: ReadonlyArray<readonly [label: string, value: string]> = [
    ['scheme-relative', '//evil'],
    ['backslash after slash', '/\\evil'],
    ['absolute URL', 'https://evil'],
    ['encoded double slash', '/%2F%2Fevil'],
    ['literal tab', '/\t/evil'],
    ['literal newline', '/\n/evil'],
    ['encoded tab', '/%09/evil'],
    ['encoded backslash', '/%5Cevil'],
    ['encoded slash after slash', '/%2F/evil'],
    ['sign-out route', '/auth/logout'],
    ['sign-in routes root', '/auth'],
    ['sign-in route behind an encoded letter', '/%61uth/login'],
    ['sign-in route through a dot segment', '/organizations/../auth/login'],
    ['non-ASCII path', '/organisations/é'],
    ['513 characters', `/${'a'.repeat(512)}`],
    ['relative path', 'organizations'],
    ['malformed percent encoding', '/%E0%A4%A'],
    ['literal space', '/a b'],
  ];
  for (const [label, value] of refused) {
    test(`givenReturnTo_whenValidated_thenOnlySameOriginPathsAccepted (refuses ${label})`, () => {
      // Given / When
      const target = validateReturnTo(value, ORIGIN);

      // Then
      assert.equal(target, DEFAULT_RETURN_TO);
    });
  }

  const accepted: ReadonlyArray<readonly [value: string, target: string]> = [
    ['/organizations', '/organizations'],
    [`/projects/${PROJECT}/deliveries?status=DEAD_LETTERED`, `/projects/${PROJECT}/deliveries?status=DEAD_LETTERED`],
    ['/organizations#members', '/organizations'],
    [`/${'a'.repeat(511)}`, `/${'a'.repeat(511)}`],
    ['/authors', '/authors'],
  ];
  for (const [value, target] of accepted) {
    test(`givenReturnTo_whenValidated_thenOnlySameOriginPathsAccepted (accepts ${value.slice(0, 60)})`, () => {
      // Given / When
      const result = validateReturnTo(value, ORIGIN);

      // Then: the parsed path and query, never the raw value or its fragment
      assert.equal(result, target);
    });
  }

  test('givenNoReturnTo_whenValidated_thenOrganizations', () => {
    // Given / When / Then
    assert.equal(validateReturnTo(null, ORIGIN), '/organizations');
    assert.equal(validateReturnTo(undefined, ORIGIN), '/organizations');
    assert.equal(validateReturnTo('', ORIGIN), '/organizations');
  });
});
