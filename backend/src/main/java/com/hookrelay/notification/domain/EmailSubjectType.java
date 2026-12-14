package com.hookrelay.notification.domain;

/**
 * What an email message is about ({@code email_messages.subject_type}, {@code docs/EMAIL_PLAN.md}
 * Section 6.1): the type of the row its {@code subject_id} names. Invitation messages are cancelled
 * by subject when their invitation closes (Section 8.4).
 */
public enum EmailSubjectType {
  INVITATION,
  MEMBERSHIP,
  ORGANIZATION,
  API_KEY,
  ENDPOINT,
  USER
}
