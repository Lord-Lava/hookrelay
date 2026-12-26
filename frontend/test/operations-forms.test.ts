import assert from 'node:assert/strict';
import { describe, test } from 'node:test';

import type { BackendProblem } from '#server/backend/problems.ts';
import { reasonToKeep } from '#lib/operations-form-state.ts';
import type { ReplayOutcome } from '#lib/operations-form-state.ts';
import { PERMISSION_DENIED } from '#server/forms.ts';
import { ENDPOINT_DISABLED_DETAIL, parseEndpoint, parseEventType, parseReplay, replayProblemOutcome } from '#server/operations-forms.ts';
import { brand } from '#lib/brand.ts';

// Server-side validation of the endpoint, subscription and replay forms (docs/FRONTEND_PLAN.md F.6 D
// and H.4) and the replay outcomes of design E.17 for console problems.

const KEY = '0f8e7d6c-5b4a-4938-8271-605f4e3d2c1b';

function form(entries: Record<string, string>): FormData {
  const data = new FormData();
  for (const [name, value] of Object.entries(entries)) {
    data.set(name, value);
  }
  return data;
}

function problem(status: number, extra: Partial<BackendProblem> = {}): BackendProblem {
  return { status, type: 'about:blank', title: 'x', detail: null, ...extra };
}

// ==================== ENDPOINT FORM TESTS ====================

describe('endpoint form', () => {
  test('givenHttpsUrlAndDescription_whenParsed_thenTrimmedValues', () => {
    // Given / When
    const parsed = parseEndpoint(form({ url: '  https://hooks.globex.example/in  ', description: ' Order events ' }));

    // Then
    assert.deepEqual(parsed, { ok: true, value: { url: 'https://hooks.globex.example/in', description: 'Order events' } });
  });

  const invalid: ReadonlyArray<readonly [name: string, entries: Record<string, string>, field: string, message: string]> = [
    ['givenEmptyUrl_whenParsed_thenUrlRequired', { url: ' ', description: '' }, 'url', 'Enter the endpoint URL.'],
    ['givenHttpUrl_whenParsed_thenHttpsHint', { url: 'http://hooks.globex.example/in', description: '' }, 'url', `Enter an HTTPS URL that ${brand.productName} may call.`],
    ['givenJavascriptUrl_whenParsed_thenHttpsHint', { url: 'javascript:alert(1)', description: '' }, 'url', `Enter an HTTPS URL that ${brand.productName} may call.`],
    ['givenUrlWithSpace_whenParsed_thenRefused', { url: 'https://hooks.example/a b', description: '' }, 'url', 'Remove spaces and line breaks from the URL.'],
    ['givenUrlOver2048Characters_whenParsed_thenRefused', { url: `https://h.example/${'a'.repeat(2048)}`, description: '' }, 'url', 'Use at most 2,048 characters.'],
    ['givenDescriptionOf161Characters_whenParsed_thenRefused', { url: 'https://h.example/', description: 'd'.repeat(161) }, 'description', 'Use at most 160 characters.'],
    [
      'givenDescriptionWithLineBreak_whenParsed_thenRefused',
      { url: 'https://h.example/', description: 'a\nb' },
      'description',
      'Remove line breaks and other control characters from the description.',
    ],
  ];
  for (const [name, entries, field, message] of invalid) {
    test(name, () => {
      // Given / When
      const parsed = parseEndpoint(form(entries));

      // Then: the field's message, and the submitted values kept for the form
      assert.equal(parsed.ok, false);
      assert.equal(parsed.ok ? null : parsed.state.fieldErrors?.[field], message);
      assert.deepEqual(parsed.ok ? null : parsed.state.values, entries);
    });
  }

  test('givenDescriptionOf160AstralCharacters_whenParsed_thenAcceptedAsTheBackendCounts', () => {
    // Given / When
    const parsed = parseEndpoint(form({ url: 'https://h.example/', description: '🚀'.repeat(160) }));

    // Then
    assert.equal(parsed.ok, true);
  });
});

// ==================== SUBSCRIPTION FORM TESTS ====================

describe('subscription form', () => {
  test('givenDottedEventType_whenParsed_thenAccepted', () => {
    // Given / When / Then
    assert.deepEqual(parseEventType(form({ eventType: ' order.paid ' })), { ok: true, value: 'order.paid' });
  });

  const invalid: ReadonlyArray<readonly [name: string, value: string]> = [
    ['givenUpperCaseEventType_whenParsed_thenRefused', 'Order.Paid'],
    ['givenEventTypeWithSlash_whenParsed_thenRefused', 'order/paid'],
    ['givenEventTypeWithDoubleDot_whenParsed_thenRefused', 'order..paid'],
    ['givenEventTypeOver128Characters_whenParsed_thenRefused', 'a'.repeat(129)],
  ];
  for (const [name, value] of invalid) {
    test(name, () => {
      // Given / When
      const parsed = parseEventType(form({ eventType: value }));

      // Then
      assert.equal(parsed.ok ? null : parsed.state.fieldErrors?.['eventType'], 'Use lower-case letters and digits separated by dots, for example order.created.');
    });
  }
});

// ==================== REPLAY FORM TESTS ====================

describe('replay form', () => {
  test('givenKeyAndReason_whenParsed_thenTrimmedReason', () => {
    // Given / When / Then
    assert.deepEqual(parseReplay(form({ idempotencyKey: KEY.toUpperCase(), reason: ' ops-ticket-4711 ' })), {
      ok: true,
      value: { idempotencyKey: KEY, reason: 'ops-ticket-4711' },
    });
  });

  test('givenBlankReason_whenParsed_thenNoReason', () => {
    // Given / When / Then: the backend then records manual-replay
    assert.deepEqual(parseReplay(form({ idempotencyKey: KEY, reason: '   ' })), { ok: true, value: { idempotencyKey: KEY, reason: null } });
  });

  test('givenReasonOf161Characters_whenParsed_thenInvalidOutcomeAndNothingSent', () => {
    // Given
    const reason = 'r'.repeat(161);

    // When
    const parsed = parseReplay(form({ idempotencyKey: KEY, reason }));

    // Then
    assert.deepEqual(parsed, { ok: false, outcome: { kind: 'invalid', message: 'Use at most 160 characters.', reason } });
  });

  test('givenFormWithoutPageKey_whenParsed_thenNotThePageForm', () => {
    // Given / When / Then
    assert.equal(parseReplay(form({ idempotencyKey: 'key-1', reason: '' })), null);
    assert.equal(parseReplay(form({ reason: '' })), null);
  });
});

// ==================== REPLAY REASON TESTS ====================

describe('replay reason after an outcome', () => {
  const kept: ReadonlyArray<readonly [name: string, outcome: ReplayOutcome, expected: string]> = [
    ['givenNewCycle_whenReasonKept_thenFieldCleared', { kind: 'started', cycleNumber: 2 }, ''],
    ['givenRepeat_whenReasonKept_thenSentReasonStays', { kind: 'already-started', cycleNumber: 2 }, 'ops-ticket-4711'],
    ['givenRefusal_whenReasonKept_thenSentReasonStays', { kind: 'refused', tone: 'danger', message: 'The delivery is not dead-lettered.' }, 'ops-ticket-4711'],
    ['givenRateLimit_whenReasonKept_thenSentReasonStays', { kind: 'refused', tone: 'warning', message: 'Too many requests. Try again in 30 seconds.' }, 'ops-ticket-4711'],
    ['givenInvalidReason_whenReasonKept_thenSentReasonStays', { kind: 'invalid', message: 'Enter at most 160 characters.', reason: 'ops-ticket-4711' }, 'ops-ticket-4711'],
  ];
  for (const [name, outcome, expected] of kept) {
    test(name, () => {
      // Given / When / Then
      assert.equal(reasonToKeep({ outcome, reason: 'ops-ticket-4711' }), expected);
    });
  }
});

// ==================== REPLAY OUTCOME TESTS ====================

describe('replay outcomes', () => {
  test('givenDisabledEndpoint_whenRefused_thenBackendSentenceAndEndpointOffered', () => {
    // Given / When / Then
    assert.deepEqual(replayProblemOutcome(problem(409, { detail: ENDPOINT_DISABLED_DETAIL }), 'req-1'), {
      kind: 'refused',
      tone: 'danger',
      message: "The delivery's endpoint is disabled; enable it before replaying.",
      endpointDisabled: true,
    });
  });

  const outcomes: ReadonlyArray<readonly [name: string, refusal: BackendProblem, message: string]> = [
    ['givenNotDeadLettered_whenRefused_thenBackendSentence', problem(409, { detail: 'Delivery is not dead-lettered' }), 'Delivery is not dead-lettered.'],
    [
      'givenReplayQuota_whenRefused_thenReplayWaitSentence',
      problem(429, { detail: 'Project replay limit exceeded', retryAfterSeconds: 40 }),
      'Too many replays for this project. Try again in 40 seconds.',
    ],
    [
      'givenConsoleRateLimit_whenRefused_thenGeneralWaitSentence',
      problem(429, { type: 'urn:hookrelay:problem:console-rate-limited', detail: 'Too many console requests', retryAfterSeconds: 12 }),
      'Too many requests. Try again in 12 seconds.',
    ],
    [
      'givenSigningUnavailable_whenRefused_thenSigningSentence',
      problem(503, { detail: 'Signing service is temporarily unavailable', retryAfterSeconds: 5 }),
      `${brand.productName} cannot sign deliveries right now. Try again in 5 seconds.`,
    ],
    [
      'givenReplayQuotaForOneSecond_whenRefused_thenSingularSecond',
      problem(429, { detail: 'Project replay limit exceeded', retryAfterSeconds: 1 }),
      'Too many replays for this project. Try again in 1 second.',
    ],
    ['givenViewerCraftedCall_whenRefused_thenPermissionSentence', problem(403, { type: 'urn:hookrelay:problem:insufficient-role' }), PERMISSION_DENIED],
    ['givenServerError_whenRefused_thenRequestId', problem(500), 'Something went wrong. Try again. If it keeps happening, contact support with this request ID: req-1.'],
  ];
  for (const [name, refusal, message] of outcomes) {
    test(name, () => {
      // Given / When
      const outcome = replayProblemOutcome(refusal, 'req-1');

      // Then: the sentence, never the problem's type or title
      assert.equal(outcome.kind === 'refused' ? outcome.message : null, message);
      assert.equal(outcome.kind === 'refused' ? outcome.endpointDisabled : 'x', undefined);
    });
  }
});
