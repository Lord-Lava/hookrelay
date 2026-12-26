import assert from 'node:assert/strict';
import { describe, test } from 'node:test';

import {
  apiKeyStatusLabel,
  attemptOutcomeLabel,
  cycleResultLabel,
  deliveryStatusLabel,
  endpointStateLabel,
  environmentLabel,
  errorCodeLegend,
  invitationDeliveryLabel,
  invitationStatusLabel,
} from '#lib/labels.ts';
import type { InvitationDeliveryStatus, StatusLabel } from '#lib/labels.ts';
import { brand } from '#lib/brand.ts';

// docs/design/dashboard.md section D.7: text always present; the tone and the glyph's shape only
// repeat it, so no state is told by colour alone (decision #71). The environment names no state and
// has no glyph.

// ==================== STATUS LABEL TESTS ====================

describe('status labels', () => {
  test('givenEveryInvitationStatus_whenLabelled_thenTextStatusColourAndGlyph', () => {
    // Given / When
    const labels = ['PENDING', 'EXPIRED'].map(invitationStatusLabel);

    // Then
    assert.deepEqual(labels, [
      { label: 'Pending', tone: 'neutral', glyph: 'ring' },
      { label: 'Expired', tone: 'warning', glyph: 'clock' },
    ]);
  });

  test('givenEveryInvitationDeliveryStatus_whenLabelled_thenTextStatusColourAndGlyph', () => {
    // Given: every status of the contract (`satisfies` fails the type check when one is added)
    const expected = {
      QUEUED: { label: 'Queued', tone: 'info', glyph: 'clock' },
      SENT: { label: 'Sent', tone: 'success', glyph: 'check' },
      FAILED: { label: 'Failed', tone: 'danger', glyph: 'cross' },
      NOT_SENT: { label: 'Not sent', tone: 'neutral', glyph: 'ring' },
    } satisfies Record<InvitationDeliveryStatus, StatusLabel>;

    // When
    const labels = Object.fromEntries(Object.keys(expected).map((status) => [status, invitationDeliveryLabel(status)]));

    // Then: "Sent" is the provider's acceptance, in the success tone like the design's badge
    assert.deepEqual(labels, expected);
  });

  const unknown: ReadonlyArray<readonly [name: string, labelOf: (value: string) => StatusLabel, value: string]> = [
    ['givenUnknownStatus_whenLabelled_thenRawValueInNeutralToneWithHollowRing', invitationStatusLabel, 'SUSPENDED'],
    ['givenPrototypeKey_whenLabelled_thenRawValueInNeutralToneWithHollowRing', invitationStatusLabel, 'constructor'],
    ['givenUnknownDeliveryStatus_whenLabelled_thenRawValueInNeutralToneWithHollowRing', invitationDeliveryLabel, 'BOUNCED'],
    ['givenPrototypeKeyAsDeliveryStatus_whenLabelled_thenRawValueInNeutralToneWithHollowRing', invitationDeliveryLabel, 'constructor'],
    ['givenLowerCaseDeliveryStatus_whenLabelled_thenRawValueInNeutralToneWithHollowRing', invitationDeliveryLabel, 'sent'],
  ];
  for (const [name, labelOf, value] of unknown) {
    test(name, () => {
      // Given / When
      const label = labelOf(value);

      // Then
      assert.deepEqual(label, { label: value, tone: 'neutral', glyph: 'ring' });
    });
  }
});

describe('project and API key labels', () => {
  test('givenEveryEnvironment_whenLabelled_thenNeutralBadgeTextWithoutGlyph', () => {
    // Given / When
    const labels = ['development', 'staging', 'production', 'constructor'].map(environmentLabel);

    // Then: the environment carries no colour meaning; an unknown one is shown raw
    assert.deepEqual(labels, [
      { label: 'Development', tone: 'neutral', glyph: 'none' },
      { label: 'Staging', tone: 'neutral', glyph: 'none' },
      { label: 'Production', tone: 'neutral', glyph: 'none' },
      { label: 'constructor', tone: 'neutral', glyph: 'none' },
    ]);
  });

  test('givenActiveAndRevokedKeys_whenLabelled_thenActiveSuccessRevokedNeutral', () => {
    // Given / When / Then
    assert.deepEqual([apiKeyStatusLabel(false), apiKeyStatusLabel(true)], [
      { label: 'Active', tone: 'success', glyph: 'check' },
      { label: 'Revoked', tone: 'neutral', glyph: 'bar' },
    ]);
  });
});

// ==================== DELIVERY LABEL TESTS (F.6) ====================

describe('delivery, attempt and endpoint labels', () => {
  test('givenEveryDeliveryStatus_whenLabelled_thenTextStatusColourAndGlyph', () => {
    // Given / When
    const labels = ['PENDING', 'IN_PROGRESS', 'RETRY_SCHEDULED', 'DELIVERED', 'DEAD_LETTERED', 'CANCELLED'].map(deliveryStatusLabel);

    // Then
    assert.deepEqual(labels, [
      { label: 'Pending', tone: 'neutral', glyph: 'ring' },
      { label: 'In progress', tone: 'neutral', glyph: 'half' },
      { label: 'Retry scheduled', tone: 'warning', glyph: 'clock' },
      { label: 'Delivered', tone: 'success', glyph: 'check' },
      { label: 'Dead-lettered', tone: 'danger', glyph: 'cross' },
      { label: 'Cancelled', tone: 'neutral', glyph: 'bar' },
    ]);
  });

  test('givenEveryAttemptOutcome_whenLabelled_thenTextStatusColourAndGlyph', () => {
    // Given / When
    const labels = ['STARTED', 'SUCCEEDED', 'RETRYABLE_FAILURE', 'PERMANENT_FAILURE', 'UNKNOWN', 'ABORTED', 'LATER'].map(attemptOutcomeLabel);

    // Then: an outcome of a newer backend is shown raw in the neutral tone
    assert.deepEqual(labels, [
      { label: 'Started', tone: 'neutral', glyph: 'ring' },
      { label: 'Succeeded', tone: 'success', glyph: 'check' },
      { label: 'Failed, will retry', tone: 'warning', glyph: 'clock' },
      { label: 'Failed permanently', tone: 'danger', glyph: 'cross' },
      { label: 'Result unknown', tone: 'warning', glyph: 'question' },
      { label: 'Aborted', tone: 'neutral', glyph: 'bar' },
      { label: 'LATER', tone: 'neutral', glyph: 'ring' },
    ]);
  });

  test('givenCycleResultsAndEndpointStates_whenLabelled_thenOpenOrDeliveryStatusAndEnabledOrDisabled', () => {
    // Given / When / Then
    assert.deepEqual([cycleResultLabel(null), cycleResultLabel('DEAD_LETTERED')], [
      { label: 'Open', tone: 'neutral', glyph: 'ring' },
      { label: 'Dead-lettered', tone: 'danger', glyph: 'cross' },
    ]);
    assert.deepEqual([endpointStateLabel(true), endpointStateLabel(false)], [
      { label: 'Enabled', tone: 'success', glyph: 'check' },
      { label: 'Disabled', tone: 'warning', glyph: 'clock' },
    ]);
  });

  test('givenKnownErrorCode_whenLabelled_thenLegendSentence', () => {
    // Given / When / Then
    assert.deepEqual(errorCodeLegend('HTTP_4XX'), { code: 'HTTP_4XX', meaning: 'The receiver answered 4XX (permanent).', recognised: true });
    assert.equal(errorCodeLegend('DNS_TIMEOUT').meaning, 'The host name could not be resolved (retried).');
  });

  const auditedCodes: ReadonlyArray<readonly [name: string, code: string, meaning: string]> = [
    [
      'givenResponseReadFailed_whenLabelled_thenOutcomeFollowsStatus',
      'RESPONSE_READ_FAILED',
      "The receiver's status arrived but its response body could not be read (the outcome follows the status).",
    ],
    [
      'givenTotalDeadlineExceeded_whenLabelled_thenRetriedOrOutcomeFollowsStatus',
      'TOTAL_DEADLINE_EXCEEDED',
      'The attempt ran past its total time limit (retried); when the limit passed while the response body was being read, the outcome follows the status.',
    ],
    [
      'givenFanoutBodyMissing_whenLabelled_thenPermanent',
      'FANOUT_BODY_MISSING',
      `${brand.productName} could not prepare the request because the delivery's stored body is missing (permanent).`,
    ],
    ['givenSigningUnavailable_whenLabelled_thenRetriedAfterAboutSixtySeconds', 'SIGNING_UNAVAILABLE', `${brand.productName} could not prepare the request (retried after about 60 seconds).`],
    ['givenPreflightFailed_whenLabelled_thenRetriedAfterAboutSixtySeconds', 'PREFLIGHT_FAILED', `${brand.productName} could not prepare the request (retried after about 60 seconds).`],
  ];
  for (const [name, code, meaning] of auditedCodes) {
    test(name, () => {
      // Given / When / Then: the sentences of the backend audit of every code the delivery engine writes
      assert.deepEqual(errorCodeLegend(code), { code, meaning, recognised: true });
    });
  }

  test('givenDesignLegend_whenEveryCodeLabelled_thenTwentyFiveRecognisedCodes', () => {
    // Given: the 25 codes the delivery engine writes (design section F.6)
    const codes = [
      'HTTP_3XX', 'HTTP_4XX', 'HTTP_408', 'HTTP_429', 'HTTP_5XX', 'TIMEOUT', 'TOTAL_DEADLINE_EXCEEDED', 'RESPONSE_READ_FAILED',
      'TLS_FAILURE', 'DNS_FAILURE', 'DNS_TIMEOUT', 'DNS_INTERRUPTED', 'DNS_CAPACITY_UNAVAILABLE', 'TRANSPORT_FAILURE',
      'SSRF_REJECTED', 'RETRY_EXHAUSTED', 'RETRY_HORIZON_EXPIRED', 'ENDPOINT_DISABLED_HORIZON_EXPIRED', 'ENDPOINT_DELETED',
      'LEASE_EXPIRED', 'LEASE_BUDGET_EXHAUSTED', 'WORKER_SATURATED', 'SIGNING_UNAVAILABLE', 'FANOUT_BODY_MISSING', 'PREFLIGHT_FAILED',
    ];

    // When
    const unrecognised = codes.filter((code) => !errorCodeLegend(code).recognised);

    // Then
    assert.equal(new Set(codes).size, 25);
    assert.deepEqual(unrecognised, []);
  });

  const unknownCodes: ReadonlyArray<readonly [name: string, code: string]> = [
    ['givenUnknownErrorCode_whenLabelled_thenRawCodeAndUnrecognised', 'QUANTUM_FLUX'],
    ['givenPrototypeKeyAsErrorCode_whenLabelled_thenRawCodeAndUnrecognised', '__proto__'],
  ];
  for (const [name, code] of unknownCodes) {
    test(name, () => {
      // Given / When / Then
      assert.deepEqual(errorCodeLegend(code), { code, meaning: 'Unrecognised code', recognised: false });
    });
  }
});
