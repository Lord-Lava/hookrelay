package com.hookrelay.delivery.repository;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.UUID;
import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.TestInstance;

/**
 * The seeded-fixture lifecycle of {@link AbstractDeliveryIntegrationTest} when JUnit reuses one
 * test instance for every test of a class ({@code @TestInstance(PER_CLASS)}, which subclasses
 * inherit): each test gets its own copy of the fixture, and the copy a test used is released after
 * it, so the next test of the same instance can take a fresh one.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@UsesSeededFixture
class SeededFixtureLifecycleIntegrationTest extends AbstractDeliveryIntegrationTest {

  private static final int SEEDED_EVENTS = 3;

  // ==================== LIFECYCLE TESTS ====================

  @RepeatedTest(2)
  void
      givenOneTestInstanceForTheClass_whenEachRepetitionChangesItsCopy_thenEveryRepetitionStartsFromTheSeededFixture() {
    // Given: the identity event and three more, seeded once for the class
    int seeded = useFixture("lifecycle", Integer.class, this::seedEvents);

    // When
    seedEvent(UUID.randomUUID(), project);

    // Then: this copy has the seeded events plus this repetition's own, never an earlier one's
    assertThat(seeded).isEqualTo(SEEDED_EVENTS + 1);
    assertThat(countEvents()).isEqualTo(seeded + 1);
  }

  // ==================== HELPERS ====================

  private int seedEvents() {
    for (int index = 0; index < SEEDED_EVENTS; index++) {
      seedEvent(UUID.randomUUID(), project);
    }
    return countEvents();
  }

  private int countEvents() {
    return jdbc.queryForObject("SELECT count(*) FROM events", Integer.class);
  }
}
