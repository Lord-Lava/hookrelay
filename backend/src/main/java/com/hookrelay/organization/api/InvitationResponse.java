package com.hookrelay.organization.api;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.hookrelay.notification.repository.EmailMessageRepository.DeliveryState;
import com.hookrelay.organization.domain.Invitation;
import java.time.Instant;
import java.util.UUID;

/**
 * An open invitation ({@code docs/openapi.yaml} schema {@code Invitation}). It never carries the
 * token or its hash. Null values are sent as {@code null}.
 *
 * @param id the invitation ID
 * @param email the invited address, normalized
 * @param role the role it grants
 * @param status {@code PENDING} or {@code EXPIRED}
 * @param createdAt when it was created
 * @param expiresAt when it stops being acceptable
 * @param createdBy who created it
 * @param delivery the delivery of its invitation email ({@code docs/EMAIL_PLAN.md} Section 10.1)
 */
@JsonInclude(JsonInclude.Include.ALWAYS)
public record InvitationResponse(
    UUID id,
    String email,
    String role,
    String status,
    Instant createdAt,
    Instant expiresAt,
    InvitationCreatorResponse createdBy,
    InvitationDeliveryResponse delivery) {

  static InvitationResponse of(Invitation invitation, DeliveryState delivery) {
    return new InvitationResponse(
        invitation.id(),
        invitation.email(),
        invitation.role().databaseValue(),
        invitation.status().name(),
        invitation.createdAt(),
        invitation.expiresAt(),
        new InvitationCreatorResponse(invitation.createdByUserId(), invitation.createdByEmail()),
        InvitationDeliveryResponse.of(delivery));
  }
}
