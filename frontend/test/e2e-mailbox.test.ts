import assert from 'node:assert/strict';
import { describe, test } from 'node:test';

import { newestInvitationLink } from '../e2e/mailbox.ts';
import type { DeliveredEmail } from '../e2e/mailbox.ts';

// The e2e suite's reading of the fake email provider's mailbox (docs/EMAIL_PLAN.md E3): the accept
// link of the newest invitation email to an address. The resend journey polls it with a second of
// slack before its click, so the first email can still be selected until the resent one arrives
// (features review M4); the earlier link is left out instead. Synthetic links and addresses only.

const INVITEE = 'invitee@example.test';
const SUBJECT = "HookRelay: You're invited to join Resend journey";
const SINCE = Date.parse('2026-12-12T10:00:00.000Z');

function link(character: string): string {
  return `https://app.localhost/invitations/accept#token=hri_${character.repeat(43)}`;
}

function email(acceptLink: string, receivedAt: string, overrides: Partial<DeliveredEmail> = {}): DeliveredEmail {
  return {
    to: [INVITEE],
    subject: SUBJECT,
    text: `Open this link to join:\n${acceptLink}\n`,
    receivedAt,
    ...overrides,
  };
}

// ==================== RESEND TESTS ====================

describe('newestInvitationLink after a resend', () => {
  test('givenFirstEmailWithinTheSlackAndNoResentEmailYet_whenEarlierLinkExcluded_thenNoLinkYet', () => {
    // Given: the first invitation's email arrived 400 ms after `since` (the resend's slack); the
    // resent one has not arrived
    const messages = [email(link('A'), '2026-12-12T10:00:00.400Z')];

    // When
    const found = newestInvitationLink(messages, { to: INVITEE, since: SINCE, excluding: link('A') });

    // Then: the poll goes on instead of returning the first link
    assert.equal(found, '');
  });

  test('givenFirstAndResentEmails_whenEarlierLinkExcluded_thenResentLink', () => {
    // Given
    const messages = [email(link('A'), '2026-12-12T10:00:00.400Z'), email(link('B'), '2026-12-12T10:00:01.700Z')];

    // When
    const found = newestInvitationLink(messages, { to: INVITEE, since: SINCE, excluding: link('A') });

    // Then
    assert.equal(found, link('B'));
  });
});

// ==================== SELECTION TESTS ====================

describe('newestInvitationLink', () => {
  test('givenSeveralInvitationEmails_whenNothingExcluded_thenNewestLink', () => {
    // Given: listed out of order, as the directory may list them
    const messages = [email(link('B'), '2026-12-12T10:00:02.000Z'), email(link('A'), '2026-12-12T10:00:01.000Z')];

    // When
    const found = newestInvitationLink(messages, { to: INVITEE, since: SINCE });

    // Then
    assert.equal(found, link('B'));
  });

  const ignored: ReadonlyArray<readonly [name: string, message: DeliveredEmail]> = [
    ['givenEmailReceivedBeforeSince_whenRead_thenNoLink', email(link('A'), '2026-12-12T09:59:59.999Z')],
    ['givenEmailToAnotherAddress_whenRead_thenNoLink', email(link('A'), '2026-12-12T10:00:01.000Z', { to: ['someone-else@example.test'] })],
    ['givenEmailThatIsNoInvitation_whenRead_thenNoLink', email(link('A'), '2026-12-12T10:00:01.000Z', { subject: 'HookRelay: An API key was created' })],
    ['givenInvitationEmailWithoutAcceptLink_whenRead_thenNoLink', email('no link', '2026-12-12T10:00:01.000Z')],
  ];
  for (const [name, message] of ignored) {
    test(name, () => {
      // Given / When
      const found = newestInvitationLink([message], { to: INVITEE, since: SINCE });

      // Then
      assert.equal(found, '');
    });
  }
});
