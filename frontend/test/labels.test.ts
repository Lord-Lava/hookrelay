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
  invitationStatusLabel,
} from '#lib/labels.ts';

// docs/design/dashboard.md section D.7: text always present, the tone only repeats it.

// ==================== STATUS LABEL TESTS ====================

describe('status labels', () => {
  test('givenEveryInvitationStatus_whenLabelled_thenTextAndStatusColour', () => {
    // Given / When
    const labels = ['PENDING', 'EXPIRED'].map(invitationStatusLabel);

    // Then
    assert.deepEqual(labels, [
      { label: 'Pending', tone: 'neutral' },
      { label: 'Expired', tone: 'warning' },
    ]);
  });

  const unknown: ReadonlyArray<readonly [name: string, value: string]> = [
    ['givenUnknownStatus_whenLabelled_thenRawValueInNeutralTone', 'SUSPENDED'],
    ['givenPrototypeKey_whenLabelled_thenRawValueInNeutralTone', 'constructor'],
  ];
  for (const [name, value] of unknown) {
    test(name, () => {
      // Given / When
      const label = invitationStatusLabel(value);

      // Then
      assert.deepEqual(label, { label: value, tone: 'neutral' });
    });
  }
});

describe('project and API key labels', () => {
  test('givenEveryEnvironment_whenLabelled_thenNeutralBadgeText', () => {
    // Given / When
    const labels = ['development', 'staging', 'production', 'constructor'].map(environmentLabel);

    // Then: the environment carries no colour meaning; an unknown one is shown raw
    assert.deepEqual(labels, [
      { label: 'Development', tone: 'neutral' },
      { label: 'Staging', tone: 'neutral' },
      { label: 'Production', tone: 'neutral' },
      { label: 'constructor', tone: 'neutral' },
    ]);
  });

  test('givenActiveAndRevokedKeys_whenLabelled_thenActiveSuccessRevokedNeutral', () => {
    // Given / When / Then
    assert.deepEqual([apiKeyStatusLabel(false), apiKeyStatusLabel(true)], [
      { label: 'Active', tone: 'success' },
      { label: 'Revoked', tone: 'neutral' },
    ]);
  });
});

// ==================== DELIVERY LABEL TESTS (F.6) ====================

describe('delivery, attempt and endpoint labels', () => {
  test('givenEveryDeliveryStatus_whenLabelled_thenTextAndStatusColour', () => {
    // Given / When
    const labels = ['PENDING', 'IN_PROGRESS', 'RETRY_SCHEDULED', 'DELIVERED', 'DEAD_LETTERED', 'CANCELLED'].map(deliveryStatusLabel);

    // Then
    assert.deepEqual(labels, [
      { label: 'Pending', tone: 'neutral' },
      { label: 'In progress', tone: 'neutral' },
      { label: 'Retry scheduled', tone: 'warning' },
      { label: 'Delivered', tone: 'success' },
      { label: 'Dead-lettered', tone: 'danger' },
      { label: 'Cancelled', tone: 'neutral' },
    ]);
  });

  test('givenEveryAttemptOutcome_whenLabelled_thenTextAndStatusColour', () => {
    // Given / When
    const labels = ['STARTED', 'SUCCEEDED', 'RETRYABLE_FAILURE', 'PERMANENT_FAILURE', 'UNKNOWN', 'ABORTED', 'LATER'].map(attemptOutcomeLabel);

    // Then: an outcome of a newer backend is shown raw in the neutral tone
    assert.deepEqual(labels, [
      { label: 'Started', tone: 'neutral' },
      { label: 'Succeeded', tone: 'success' },
      { label: 'Failed, will retry', tone: 'warning' },
      { label: 'Failed permanently', tone: 'danger' },
      { label: 'Result unknown', tone: 'warning' },
      { label: 'Aborted', tone: 'neutral' },
      { label: 'LATER', tone: 'neutral' },
    ]);
  });

  test('givenCycleResultsAndEndpointStates_whenLabelled_thenOpenOrDeliveryStatusAndEnabledOrDisabled', () => {
    // Given / When / Then
    assert.deepEqual([cycleResultLabel(null), cycleResultLabel('DEAD_LETTERED')], [
      { label: 'Open', tone: 'neutral' },
      { label: 'Dead-lettered', tone: 'danger' },
    ]);
    assert.deepEqual([endpointStateLabel(true), endpointStateLabel(false)], [
      { label: 'Enabled', tone: 'success' },
      { label: 'Disabled', tone: 'warning' },
    ]);
  });

  test('givenKnownErrorCode_whenLabelled_thenLegendSentence', () => {
    // Given / When / Then
    assert.deepEqual(errorCodeLegend('HTTP_4XX'), { code: 'HTTP_4XX', meaning: 'The receiver answered 4XX (permanent).', recognised: true });
    assert.equal(errorCodeLegend('DNS_TIMEOUT').meaning, 'The host name could not be resolved (retried).');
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
