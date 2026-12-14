package com.hookrelay.notification.domain;

import java.util.Locale;

/**
 * The transactional emails of catalogue v1 ({@code docs/EMAIL_PLAN.md} Section 8.1, decision
 * D-E15): eleven kinds, each from an action that exists in the code. Every kind is mandatory
 * transactional mail: no marketing content, no tracking, no unsubscribe link.
 *
 * <p>{@link #priority()} orders due messages when the sending budget is constrained (decision
 * D-E46): 1 for takeover and access-loss signals, 2 for invitations, 3 for membership news, 4 for
 * reminders; oldest first within a priority. It is stored per row at enqueue.
 *
 * <p>Security kinds ({@link #security()}, every kind except the two invitation kinds) never roll
 * back the action that caused them (decision D-E29): a failure to enqueue one is counted and
 * logged, not thrown.
 */
public enum EmailKind {
  INVITATION(EmailSubjectType.INVITATION, 2),
  INVITATION_REMINDER(EmailSubjectType.INVITATION, 4),
  MEMBER_JOINED(EmailSubjectType.MEMBERSHIP, 3),
  MEMBER_ROLE_CHANGED(EmailSubjectType.MEMBERSHIP, 1),
  MEMBER_REMOVED(EmailSubjectType.MEMBERSHIP, 1),
  MEMBER_LEFT(EmailSubjectType.MEMBERSHIP, 3),
  ORGANIZATION_DEACTIVATED(EmailSubjectType.ORGANIZATION, 1),
  API_KEY_CREATED(EmailSubjectType.API_KEY, 1),
  API_KEY_REVOKED(EmailSubjectType.API_KEY, 1),
  ENDPOINT_SIGNING_SECRET_ROTATED(EmailSubjectType.ENDPOINT, 1),
  ACCOUNT_DELETION_REQUESTED(EmailSubjectType.USER, 1);

  /** The template version every kind of catalogue v1 starts with. */
  public static final int INITIAL_TEMPLATE_VERSION = 1;

  private final EmailSubjectType subjectType;
  private final int priority;

  EmailKind(EmailSubjectType subjectType, int priority) {
    this.subjectType = subjectType;
    this.priority = priority;
  }

  /** What the message's {@code subject_id} names. */
  public EmailSubjectType subjectType() {
    return subjectType;
  }

  /** The budget priority of D-E46: 1 is sent first. */
  public int priority() {
    return priority;
  }

  /** Whether this is one of the two invitation kinds, which carry the invitation's token. */
  public boolean invitation() {
    return subjectType == EmailSubjectType.INVITATION;
  }

  /** Whether this is a security kind: enqueueing it never rolls back its action (D-E29). */
  public boolean security() {
    return !invitation();
  }

  /** Whether the message belongs to an organization ({@code organization_id} is set). */
  public boolean organizationScoped() {
    return this != ACCOUNT_DELETION_REQUESTED;
  }

  /** The template version written with a new message of this kind. */
  public int templateVersion() {
    return INITIAL_TEMPLATE_VERSION;
  }

  /** The bounded {@code kind} tag value of the email meters: the name in lower case. */
  public String tagValue() {
    return name().toLowerCase(Locale.ROOT);
  }
}
