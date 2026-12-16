import assert from 'node:assert/strict';
import { describe, test } from 'node:test';

import type { BackendProblem } from '#server/backend/problems.ts';
import {
  parseId,
  parseInvitation,
  parseOrganizationName,
  parseRole,
  PERMISSION_DENIED,
  problemState,
  unexpectedState,
} from '#server/forms.ts';
import { brand } from '#lib/brand.ts';

// Server-side validation of the F.4 forms (docs/FRONTEND_PLAN.md F.4 H.1) and the sentences of
// docs/design/dashboard.md section F.5 for console problems in forms.

function form(entries: Record<string, string>): FormData {
  const data = new FormData();
  for (const [name, value] of Object.entries(entries)) {
    data.set(name, value);
  }
  return data;
}

function problem(status: number, type = 'about:blank', extra: Partial<BackendProblem> = {}): BackendProblem {
  return { status, type, title: 'x', detail: null, ...extra };
}

// ==================== VALIDATION TESTS ====================

describe('form validation', () => {
  test('givenNameWithSurroundingSpace_whenParsed_thenTrimmedName', () => {
    // Given / When
    const parsed = parseOrganizationName(form({ name: '  Acme Payments  ' }));

    // Then
    assert.deepEqual(parsed, { ok: true, value: 'Acme Payments' });
  });

  const badNames: ReadonlyArray<readonly [name: string, value: string, message: string]> = [
    ['givenBlankName_whenParsed_thenFieldErrorAndValueKept', '   ', 'Enter an organization name.'],
    ['givenNameOf121Characters_whenParsed_thenFieldError', 'a'.repeat(121), 'Use at most 120 characters.'],
    ['givenNameWithLineBreak_whenParsed_thenFieldError', 'Acme\nPayments', 'Remove line breaks and other control characters from the name.'],
  ];
  for (const [name, value, message] of badNames) {
    test(name, () => {
      // Given / When
      const parsed = parseOrganizationName(form({ name: value }));

      // Then
      assert.deepEqual(parsed, { ok: false, state: { status: 'error', fieldErrors: { name: message }, values: { name: value } } });
    });
  }

  test('givenNameOf120EmojiAnd121Emoji_whenParsed_thenCodePointsCountedAsTheBackendCounts', () => {
    // Given: 120 astral characters are 240 UTF-16 units; the backend counts 120 code points
    const accepted = '\u{1F680}'.repeat(120);
    const refused = '\u{1F680}'.repeat(121);

    // When
    const first = parseOrganizationName(form({ name: accepted }));
    const second = parseOrganizationName(form({ name: refused }));

    // Then
    assert.deepEqual(first, { ok: true, value: accepted });
    assert.equal(second.ok, false);
    assert.deepEqual(second.ok ? null : second.state.fieldErrors, { name: 'Use at most 120 characters.' });
  });

  test('givenMissingNameField_whenParsed_thenFieldError', () => {
    // Given / When
    const parsed = parseOrganizationName(new FormData());

    // Then
    assert.equal(parsed.ok, false);
  });

  test('givenValidInvitation_whenParsed_thenTrimmedEmailAndRole', () => {
    // Given / When
    const parsed = parseInvitation(form({ email: ' chen@acme.example ', role: 'developer' }));

    // Then
    assert.deepEqual(parsed, { ok: true, value: { email: 'chen@acme.example', role: 'developer' } });
  });

  const badInvitations: ReadonlyArray<readonly [name: string, email: string, role: string, fields: readonly string[]]> = [
    ['givenEmailWithoutAt_whenParsed_thenEmailError', 'chen.acme.example', 'viewer', ['email']],
    ['givenEmailWithTwoAts_whenParsed_thenEmailError', 'chen@@acme.example', 'viewer', ['email']],
    ['givenEmailWithSpace_whenParsed_thenEmailError', 'chen wu@acme.example', 'viewer', ['email']],
    ['givenNonAsciiEmail_whenParsed_thenEmailError', 'chén@acme.example', 'viewer', ['email']],
    // The backend's EmailAddresses.STRUCTURAL: characters that would make one address a list, a
    // display name or a comment in a mail header (features re-review N1)
    ...[...',;<>"()[]\\:'].map(
      (character) =>
        [
          `givenEmailWithHeaderCharacter${character.codePointAt(0)}_whenParsed_thenEmailError`,
          `chen${character}wu@acme.example`,
          'viewer',
          ['email'],
        ] as const,
    ),
    ['givenHeaderCharacterInTheDomain_whenParsed_thenEmailError', 'chen@acme,example', 'viewer', ['email']],
    ['givenUnknownRole_whenParsed_thenRoleError', 'chen@acme.example', 'superuser', ['role']],
    ['givenNothing_whenParsed_thenBothErrors', '', '', ['email', 'role']],
  ];
  for (const [name, email, role, fields] of badInvitations) {
    test(name, () => {
      // Given / When
      const parsed = parseInvitation(form({ email, role }));

      // Then
      assert.equal(parsed.ok, false);
      assert.deepEqual(Object.keys(parsed.ok ? {} : (parsed.state.fieldErrors ?? {})), fields);
    });
  }

  test('givenIdsAndRoles_whenParsed_thenOnlyUuidsAndTheFourRolesPass', () => {
    // Given
    const data = form({ userId: '5D1C0E2A-7B3F-4A6E-9C8D-1F2E3A4B5C6D', bad: '5d1c0e2a', role: 'owner', other: 'root' });

    // When / Then
    assert.equal(parseId(data, 'userId'), '5d1c0e2a-7b3f-4a6e-9c8d-1f2e3a4b5c6d');
    assert.equal(parseId(data, 'bad'), null);
    assert.equal(parseId(data, 'missing'), null);
    assert.equal(parseRole(data), 'owner');
    assert.equal(parseRole(data, 'other'), null);
  });
});

// ==================== PROBLEM SENTENCE TESTS ====================

describe('problem sentences', () => {
  const sentences: ReadonlyArray<readonly [name: string, input: BackendProblem, expected: string]> = [
    ['givenInsufficientRole_whenShownInForm_thenPermissionSentence', problem(403, 'urn:hookrelay:problem:insufficient-role'), PERMISSION_DENIED],
    [
      'givenLastOwner_whenShownInForm_thenKeepOneOwnerSentence',
      problem(409, 'urn:hookrelay:problem:last-owner'),
      'An organization must keep at least one owner. Make another member an owner first.',
    ],
    [
      'givenOrganizationLimit_whenShownInForm_thenLimitSentenceWithDetail',
      problem(409, 'urn:hookrelay:problem:organization-limit-reached', { detail: 'Organization limit reached' }),
      'You cannot create more organizations. Organization limit reached.',
    ],
    [
      'givenAddressUnavailable_whenShownInForm_thenGenericSentence',
      problem(409, 'urn:hookrelay:problem:invitation-address-unavailable', { detail: 'Invitation cannot be created for this address.' }),
      'An invitation cannot be created for this address.',
    ],
    [
      'givenAboutBlankConflict_whenShownInForm_thenBackendDetail',
      problem(409, 'about:blank', { detail: 'Too many pending invitations' }),
      'Too many pending invitations',
    ],
    [
      'givenRateLimited_whenShownInForm_thenRetryAfterSeconds',
      problem(429, 'urn:hookrelay:problem:console-rate-limited', { retryAfterSeconds: 40 }),
      'Too many requests. Try again in 40 seconds.',
    ],
    ['givenServiceUnavailable_whenShownInForm_thenWaitSentence', problem(503, 'about:blank', { retryAfterSeconds: 5 }), `${brand.productName} is temporarily unavailable. Try again in 5 seconds.`],
    [
      'givenRateLimitedForOneSecond_whenShownInForm_thenSingularSecond',
      problem(429, 'urn:hookrelay:problem:console-rate-limited', { retryAfterSeconds: 1 }),
      'Too many requests. Try again in 1 second.',
    ],
    ['givenTooLarge_whenShownInForm_thenTooLargeSentence', problem(413), 'This request is too large.'],
  ];
  for (const [name, input, expected] of sentences) {
    test(name, () => {
      // Given / When
      const state = problemState(input, 'invitation-create', 'req-1');

      // Then
      assert.equal(state.status, 'error');
      assert.equal(state.message, expected);
      assert.ok(!(state.message ?? '').includes('urn:'), 'no problem type URI');
    });
  }

  test('givenAlreadyMember_whenShownInForm_thenTheSubmittedAddressNamed', () => {
    // Given / When
    const state = problemState(problem(409, 'urn:hookrelay:problem:already-member'), 'invitation-create', 'req-1', {
      email: 'chen@acme.example',
    });

    // Then
    assert.equal(state.message, 'chen@acme.example is already a member.');
  });

  test('givenBadRequestWithFieldErrors_whenShownInForm_thenOnlyThisFormsFieldsKept', () => {
    // Given
    const input = problem(400, 'about:blank', { errors: { name: 'size must be between 1 and 120', other: 'x' } });

    // When
    const state = problemState(input, 'organization-rename', 'req-1', { name: '' });

    // Then
    assert.deepEqual(state, {
      status: 'error',
      message: 'Check the highlighted fields.',
      fieldErrors: { name: 'size must be between 1 and 120' },
      values: { name: '' },
    });
  });

  const projectSentences: ReadonlyArray<readonly [name: string, input: BackendProblem, context: Parameters<typeof problemState>[1], expected: string]> = [
    [
      'givenApiKeyLimitReached_whenShownInKeyForm_thenRevokeAKeySentence',
      problem(409, 'urn:hookrelay:problem:api-key-limit-reached', { detail: 'API key limit reached' }),
      'api-key-create',
      'This project has the most active API keys allowed. Revoke a key you no longer use, then try again.',
    ],
    [
      'givenProjectNameAndEnvironmentTaken_whenShownInProjectForm_thenBackendDetail',
      problem(409, 'about:blank', { detail: 'A project with this name and environment already exists' }),
      'project-create',
      'A project with this name and environment already exists',
    ],
    [
      'givenProjectLimitReached_whenShownInProjectForm_thenBackendDetail',
      problem(409, 'about:blank', { detail: 'Project limit reached' }),
      'project-create',
      'Project limit reached',
    ],
    [
      'givenViewerCraftedKeyCreation_whenBackendRefused_thenPermissionSentence',
      problem(403, 'urn:hookrelay:problem:insufficient-role'),
      'api-key-create',
      PERMISSION_DENIED,
    ],
  ];
  for (const [name, input, context, expected] of projectSentences) {
    test(name, () => {
      // Given / When
      const state = problemState(input, context, 'req-1');

      // Then
      assert.equal(state.message, expected);
    });
  }

  test('givenBadRequestWithEnvironmentError_whenShownInProjectForm_thenBothFieldsKept', () => {
    // Given
    const input = problem(400, 'about:blank', { errors: { environment: 'must be development, staging or production', name: 'x' } });

    // When
    const state = problemState(input, 'project-create', 'req-1');

    // Then
    assert.deepEqual(state.fieldErrors, { environment: 'must be development, staging or production', name: 'x' });
  });

  test('givenServerError_whenShownInForm_thenRequestIdOnly', () => {
    // Given / When
    const state = problemState(problem(500, 'about:blank', { detail: 'java.lang.IllegalStateException at x' }), 'member-change', 'req-42');

    // Then
    assert.deepEqual(state, unexpectedState('req-42'));
    assert.ok((state.message ?? '').includes('req-42'));
    assert.ok(!(state.message ?? '').includes('Exception'));
  });
});

// ==================== ENDPOINT FORM PROBLEM TESTS (F.6) ====================

describe('invitation form problems', () => {
  test('givenAddressRejectedWithoutFieldMap_whenShownInInvitationForm_thenEmailFieldError', () => {
    // Given: the backend's address rule answers a 400 without `errors` (features re-review N1)
    const rejected = problem(400, 'about:blank', { detail: 'email must be 3 to 320 printable ASCII characters' });

    // When
    const state = problemState(rejected, 'invitation-create', 'req-1', { email: 'a,b@acme.example', role: 'viewer' });

    // Then: the email field is highlighted, the detail is not shown
    assert.equal(state.message, 'Check the highlighted fields.');
    assert.deepEqual(state.fieldErrors, { email: 'Enter an email address, like name@example.com.' });
  });
});

describe('endpoint form problems', () => {
  test('givenUrlRejectedWithoutFieldMap_whenShownInEndpointForm_thenUrlFieldError', () => {
    // Given: the backend's URL validation (SSRF policy, scheme, port) answers a 400 without `errors`
    const rejected = problem(400, 'about:blank', { detail: 'Invalid URL' });

    // When
    const state = problemState(rejected, 'endpoint-create', 'req-1', { url: 'https://10.0.0.1/hook' });

    // Then
    assert.deepEqual(state, {
      status: 'error',
      message: 'Check the highlighted fields.',
      fieldErrors: { url: `Enter an HTTPS URL that ${brand.productName} may call.` },
      values: { url: 'https://10.0.0.1/hook' },
    });
  });

  test('givenSigningUnavailable_whenShownInEndpointForm_thenSigningSentence', () => {
    // Given / When
    const state = problemState(problem(503, 'about:blank', { detail: 'Signing service is temporarily unavailable', retryAfterSeconds: 5 }), 'endpoint-rotate', 'req-1');

    // Then: apart from a database 503
    assert.equal(state.message, `${brand.productName} cannot create signing secrets right now. Try again in 5 seconds.`);
  });

  test('givenEnableWithoutSecret_whenShownForEndpointState_thenTheApiSentence', () => {
    // Given / When
    const state = problemState(problem(400, 'about:blank', { detail: 'Rotate the signing secret before enabling this endpoint' }), 'endpoint-state', 'req-1');

    // Then
    assert.equal(state.message, 'Rotate the signing secret before enabling this endpoint.');
    assert.equal(state.fieldErrors, undefined);
  });

  test('givenEndpointUrlConflict_whenShownInEndpointForm_thenBackendDetail', () => {
    // Given / When
    const state = problemState(problem(409, 'about:blank', { detail: 'Endpoint URL already exists for this project' }), 'endpoint-create', 'req-1');

    // Then
    assert.equal(state.message, 'Endpoint URL already exists for this project');
  });
});
