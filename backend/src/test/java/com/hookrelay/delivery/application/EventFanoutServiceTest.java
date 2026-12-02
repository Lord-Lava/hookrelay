package com.hookrelay.delivery.application;

import static org.assertj.core.api.Assertions.assertThat;

import com.hookrelay.retention.RetentionProperties;
import java.time.Duration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.junit.jupiter.MockitoExtension;

/**
 * Pure unit test for the constant {@link EventFanoutService} uses to decide whether retention rule
 * R1 can have purged an outbox row. The fan-out behaviour itself is proven against PostgreSQL and
 * RabbitMQ by {@code FanoutIntegrationTest}.
 */
@ExtendWith(MockitoExtension.class)
class EventFanoutServiceTest {

  // ==================== PURGE AGE TESTS ====================

  @Test
  void givenRetentionValidation_whenComparedToPurgeableAge_thenEqualToShortestOutboxPublishedAge() {
    // Given
    Duration shortestAccepted =
        Duration.ofHours(RetentionProperties.MIN_OUTBOX_PUBLISHED_AGE_HOURS);

    // When
    Duration purgeable = EventFanoutService.MIN_PURGEABLE_OUTBOX_AGE;

    // Then: the guard is a necessary condition for every outbox-published-age startup accepts
    assertThat(purgeable).isEqualTo(shortestAccepted);
  }
}
