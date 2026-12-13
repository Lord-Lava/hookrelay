package com.hookrelay.notification.domain;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Arrays;
import java.util.Set;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * The state machine of {@code docs/EMAIL_PLAN.md} Section 7.1: exactly the diagram's edges are
 * legal, the terminal states have none.
 */
class EmailMessageStateTest {

  /** The diagram's edges, written out independently of the enum's table. */
  private static final Set<String> EDGES =
      Set.of(
          "PENDING>SENDING",
          "PENDING>FAILED",
          "PENDING>CANCELLED",
          "RETRY_SCHEDULED>SENDING",
          "RETRY_SCHEDULED>FAILED",
          "RETRY_SCHEDULED>CANCELLED",
          "SENDING>SENT",
          "SENDING>RETRY_SCHEDULED",
          "SENDING>FAILED",
          "SENDING>CANCELLED");

  static Stream<Arguments> everyPair() {
    return Arrays.stream(EmailMessageState.values())
        .flatMap(
            from -> Arrays.stream(EmailMessageState.values()).map(to -> Arguments.of(from, to)));
  }

  @ParameterizedTest(name = "{0} -> {1}")
  @MethodSource("everyPair")
  void givenEveryStatePair_whenTransitionChecked_thenOnlyDiagramEdgesAllowed(
      EmailMessageState from, EmailMessageState to) {
    // When
    boolean allowed = EmailMessageState.canTransition(from, to);

    // Then
    assertThat(allowed).isEqualTo(EDGES.contains(from + ">" + to));
  }

  @Test
  void givenStates_whenClassified_thenWaitingAndTerminalAsTheDiagram() {
    // When / Then
    assertThat(Arrays.stream(EmailMessageState.values()).filter(EmailMessageState::waiting))
        .containsExactly(EmailMessageState.PENDING, EmailMessageState.RETRY_SCHEDULED);
    assertThat(Arrays.stream(EmailMessageState.values()).filter(EmailMessageState::terminal))
        .containsExactly(
            EmailMessageState.SENT, EmailMessageState.FAILED, EmailMessageState.CANCELLED);
    assertThat(Arrays.stream(EmailMessageState.values()).filter(EmailMessageState::canEnqueueAs))
        .containsExactly(EmailMessageState.PENDING, EmailMessageState.CANCELLED);
  }

  @Test
  void givenReasons_whenTagged_thenLowerCaseNamesWithinTheColumnPattern() {
    // When / Then: every code fits email_messages.last_error_code's CHECK
    Stream.concat(
            Arrays.stream(CancelReason.values()).map(Enum::name),
            Arrays.stream(FailureReason.values()).map(Enum::name))
        .forEach(code -> assertThat(code).matches("[A-Z][A-Z0-9_]{2,47}"));
    assertThat(CancelReason.RECIPIENT_LIMIT.tagValue()).isEqualTo("recipient_limit");
    assertThat(FailureReason.CONTENT_UNAVAILABLE.tagValue()).isEqualTo("content_unavailable");
  }
}
