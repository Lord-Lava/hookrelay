/**
 * The mailbox of the fake email provider (scripts/fake-resend.py writes one JSON file per delivered
 * message): the accept link of an invitation email. Pure, so the unit tests check it
 * (`test/e2e-mailbox.test.ts`); `support.ts` reads the directory and polls.
 */

/** One delivered message: the fields the suite reads. */
export interface DeliveredEmail {
  readonly to?: readonly string[];
  readonly subject?: string;
  readonly text?: string;
  readonly receivedAt?: string;
}

export interface InvitationEmailQuery {
  /** The invited address. */
  readonly to: string;
  /** Epoch milliseconds: a message received before it belongs to an earlier invitation. */
  readonly since: number;
  /**
   * An accept link the test has read already: its messages are left out. A resend's email can
   * arrive after the poll starts, while the earlier email still lies within `since`'s slack.
   */
  readonly excluding?: string;
}

const ACCEPT_LINK = /https:\/\/[^\s"<>]+\/invitations\/accept#token=hri_[A-Za-z0-9_-]{43}/;

/** The accept link of the newest invitation email that `query` selects, or '' while none has arrived. */
export function newestInvitationLink(messages: readonly DeliveredEmail[], query: InvitationEmailQuery): string {
  const newest = messages
    .filter((message) => (message.to ?? []).includes(query.to) && (message.subject ?? '').includes("You're invited to join"))
    .map((message) => ({ receivedAt: Date.parse(message.receivedAt ?? ''), link: message.text?.match(ACCEPT_LINK)?.[0] ?? '' }))
    .filter((message) => message.receivedAt >= query.since && message.link !== query.excluding)
    .sort((left, right) => right.receivedAt - left.receivedAt)[0];
  return newest?.link ?? '';
}
