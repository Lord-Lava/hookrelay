package com.hookrelay.notification.domain;

import java.util.Locale;

/**
 * Why a message was cancelled: its {@code last_error_code} ({@code docs/EMAIL_PLAN.md} Sections 7.1
 * and 8.4). A cancelled message was not sent and never will be.
 */
public enum CancelReason {
  /** Enqueued while {@code hookrelay.notification.email.enabled=false}. */
  EMAIL_DISABLED,
  /** The invitation was revoked, accepted or expired, or closed otherwise. */
  INVITATION_CLOSED,
  /** The invitation's token was replaced (a re-invitation): the mailed link would not work. */
  TOKEN_REPLACED,
  /** The organization was deactivated. */
  ORGANIZATION_DEACTIVATED,
  /** The recipient user is no longer an eligible recipient at send time. */
  RECIPIENT_INELIGIBLE,
  /** The recipient's account was deleted (Section 14.2). */
  RECIPIENT_DELETED,
  /** A reminder that would exceed a recipient cap at send time (D-E47). */
  RECIPIENT_LIMIT;

  /** The value of the {@code reason} tag. */
  public String tagValue() {
    return name().toLowerCase(Locale.ROOT);
  }
}
