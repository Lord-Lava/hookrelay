package com.hookrelay.organization.api;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.hookrelay.notification.repository.EmailMessageRepository.DeliveryState;
import java.time.Instant;
import java.util.List;

/**
 * The delivery of an invitation's email ({@code docs/openapi.yaml} schema {@code
 * InvitationDelivery}, {@code docs/EMAIL_PLAN.md} Section 10.1): the state of its newest invitation
 * email. {@code SENT} means the email provider accepted it, not that it reached the inbox; {@code
 * NOT_SENT} is a cancelled mail or none at all (an invitation older than the email outbox, or email
 * disabled). The reminder's state is not shown.
 *
 * @param status {@code QUEUED}, {@code SENT}, {@code FAILED} or {@code NOT_SENT}
 * @param updatedAt when that state was reached (the queueing time while it is queued), or null
 */
@JsonInclude(JsonInclude.Include.ALWAYS)
public record InvitationDeliveryResponse(String status, Instant updatedAt) {

  /** Every status, in the order of the {@code InvitationDelivery} schema's enum. */
  public static final List<String> STATUSES = List.of("QUEUED", "SENT", "FAILED", "NOT_SENT");

  static final InvitationDeliveryResponse NOT_SENT =
      new InvitationDeliveryResponse("NOT_SENT", null);

  static InvitationDeliveryResponse of(DeliveryState state) {
    if (state == null) {
      return NOT_SENT;
    }
    String status =
        switch (state.state()) {
          case PENDING, SENDING, RETRY_SCHEDULED -> "QUEUED";
          case SENT -> "SENT";
          case FAILED -> "FAILED";
          case CANCELLED -> "NOT_SENT";
        };
    return new InvitationDeliveryResponse(status, state.updatedAt());
  }
}
