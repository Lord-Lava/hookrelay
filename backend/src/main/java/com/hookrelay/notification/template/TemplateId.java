package com.hookrelay.notification.template;

import com.hookrelay.notification.domain.EmailKind;

/**
 * Every template of catalogue v1 ({@code docs/EMAIL_PLAN.md} Section 8.1): one per kind, two for
 * {@code MEMBER_REMOVED}, whose removed user gets a variant without the remover's address (review
 * L9).
 */
public enum TemplateId {
  INVITATION(EmailKind.INVITATION),
  INVITATION_REMINDER(EmailKind.INVITATION_REMINDER),
  MEMBER_JOINED(EmailKind.MEMBER_JOINED),
  MEMBER_ROLE_CHANGED(EmailKind.MEMBER_ROLE_CHANGED),
  /** The security group's copy of a removal, with the remover. */
  MEMBER_REMOVED(EmailKind.MEMBER_REMOVED),
  /** The removed user's copy, without the remover's address (review L9). */
  MEMBER_REMOVED_SELF(EmailKind.MEMBER_REMOVED),
  MEMBER_LEFT(EmailKind.MEMBER_LEFT),
  ORGANIZATION_DEACTIVATED(EmailKind.ORGANIZATION_DEACTIVATED),
  API_KEY_CREATED(EmailKind.API_KEY_CREATED),
  API_KEY_REVOKED(EmailKind.API_KEY_REVOKED),
  ENDPOINT_SIGNING_SECRET_ROTATED(EmailKind.ENDPOINT_SIGNING_SECRET_ROTATED),
  ACCOUNT_DELETION_REQUESTED(EmailKind.ACCOUNT_DELETION_REQUESTED);

  private final EmailKind kind;

  TemplateId(EmailKind kind) {
    this.kind = kind;
  }

  /** The kind this template renders. */
  public EmailKind kind() {
    return kind;
  }
}
