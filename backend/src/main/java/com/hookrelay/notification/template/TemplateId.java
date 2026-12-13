package com.hookrelay.notification.template;

import com.hookrelay.notification.domain.EmailKind;

/**
 * Every template of catalogue v1 ({@code docs/EMAIL_PLAN.md} Section 8.1): one per kind, two for
 * {@code MEMBER_REMOVED}, whose removed user gets a variant without the remover's address (review
 * L9).
 */
public enum TemplateId {
  INVITATION(EmailKind.INVITATION),
  INVITATION_REMINDER(EmailKind.INVITATION_REMINDER);

  private final EmailKind kind;

  TemplateId(EmailKind kind) {
    this.kind = kind;
  }

  /** The kind this template renders. */
  public EmailKind kind() {
    return kind;
  }
}
