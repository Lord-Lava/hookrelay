import assert from 'node:assert/strict';
import { describe, test } from 'node:test';

import { invitationStatusLabel } from '#lib/labels.ts';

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
