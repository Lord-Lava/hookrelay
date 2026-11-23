package com.hookrelay.testsupport.time;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.junit.jupiter.MockitoExtension;

/** Unit tests for {@link MutableClock}. */
@ExtendWith(MockitoExtension.class)
class MutableClockTest {

  private static final Instant START = Instant.parse("2026-11-23T12:00:00Z");

  @Test
  void givenMutableClock_whenAdvancedAndSet_thenInstantFollows() {
    // Given
    MutableClock clock = new MutableClock(START);

    // When
    clock.advance(Duration.ofSeconds(90));
    Instant advanced = clock.instant();
    clock.set(START.minusSeconds(5));

    // Then
    assertThat(advanced).isEqualTo(START.plusSeconds(90));
    assertThat(clock.instant()).isEqualTo(START.minusSeconds(5));
    assertThat(clock.getZone()).isEqualTo(ZoneOffset.UTC);
  }

  @Test
  void givenZonedView_whenOriginalAdvanced_thenViewSharesInstant() {
    // Given
    MutableClock clock = new MutableClock(START);
    Clock zoned = clock.withZone(ZoneId.of("Europe/Berlin"));

    // When
    clock.advance(Duration.ofMinutes(1));

    // Then
    assertThat(zoned.instant()).isEqualTo(START.plusSeconds(60));
    assertThat(zoned.getZone()).isEqualTo(ZoneId.of("Europe/Berlin"));
  }
}
