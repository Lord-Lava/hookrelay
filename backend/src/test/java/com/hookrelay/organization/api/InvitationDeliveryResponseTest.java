package com.hookrelay.organization.api;

import static org.assertj.core.api.Assertions.assertThat;

import com.hookrelay.notification.domain.EmailMessageState;
import com.hookrelay.notification.repository.EmailMessageRepository.DeliveryState;
import java.time.Instant;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/**
 * Pure unit tests of {@link InvitationDeliveryResponse}, the state mapping of {@code
 * docs/EMAIL_PLAN.md} Section 10.1.
 */
class InvitationDeliveryResponseTest {

  private static final Instant AT = Instant.parse("2026-12-12T10:00:00Z");

  @ParameterizedTest
  @CsvSource({
    "PENDING, QUEUED",
    "SENDING, QUEUED",
    "RETRY_SCHEDULED, QUEUED",
    "SENT, SENT",
    "FAILED, FAILED",
    "CANCELLED, NOT_SENT"
  })
  void givenMessageState_whenMapped_thenDocumentedStatus(EmailMessageState state, String status) {
    // When
    InvitationDeliveryResponse delivery =
        InvitationDeliveryResponse.of(new DeliveryState(state, AT));

    // Then
    assertThat(delivery.status()).isEqualTo(status).isIn(InvitationDeliveryResponse.STATUSES);
    assertThat(delivery.updatedAt()).isEqualTo(AT);
  }

  @Test
  void givenNoMessage_whenMapped_thenNotSentWithoutTime() {
    // When
    InvitationDeliveryResponse delivery = InvitationDeliveryResponse.of(null);

    // Then
    assertThat(delivery).isEqualTo(new InvitationDeliveryResponse("NOT_SENT", null));
  }
}
