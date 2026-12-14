package com.hookrelay.event.application;

import static org.assertj.core.api.Assertions.assertThat;

import com.hookrelay.event.api.CreateEventRequest;
import jakarta.validation.Validation;
import jakarta.validation.Validator;
import jakarta.validation.ValidatorFactory;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

class EventIngestionContractTest {
  private static final ValidatorFactory VALIDATOR_FACTORY =
      Validation.buildDefaultValidatorFactory();
  private static final Validator VALIDATOR = VALIDATOR_FACTORY.getValidator();

  private final JsonMapper objectMapper = JsonMapper.builder().build();

  @AfterAll
  static void closeValidatorFactory() {
    VALIDATOR_FACTORY.close();
  }

  @Test
  void acceptsLowercaseEventTypeAndObjectPayload() throws Exception {
    CreateEventRequest request =
        new CreateEventRequest(
            "payment.succeeded", objectMapper.readTree("{\"paymentId\":\"pay_123\"}"));
    assertThat(VALIDATOR.validate(request)).isEmpty();
  }

  @Test
  void rejectsUppercaseEventType() throws Exception {
    CreateEventRequest request =
        new CreateEventRequest(
            "Payment.Succeeded", objectMapper.readTree("{\"paymentId\":\"pay_123\"}"));
    assertThat(VALIDATOR.validate(request)).isNotEmpty();
  }

  // The developer documentation's event-type-format claim cites the length and separator rules.

  @Test
  void givenEventTypeOf128Characters_whenValidated_thenAccepted() throws Exception {
    // Given
    CreateEventRequest request = new CreateEventRequest(eventTypeOfLength(128), objectData());

    // When / Then
    assertThat(VALIDATOR.validate(request)).isEmpty();
  }

  @Test
  void givenEventTypeOf129Characters_whenValidated_thenRejected() throws Exception {
    // Given
    CreateEventRequest request = new CreateEventRequest(eventTypeOfLength(129), objectData());

    // When / Then
    assertThat(VALIDATOR.validate(request))
        .anyMatch(v -> v.getPropertyPath().toString().equals("eventType"));
  }

  @ParameterizedTest
  @ValueSource(strings = {".order", "order.", "order..created", "order._created", "order created"})
  void givenMisplacedSeparatorOrOtherCharacter_whenValidated_thenRejected(String eventType)
      throws Exception {
    // Given
    CreateEventRequest request = new CreateEventRequest(eventType, objectData());

    // When / Then
    assertThat(VALIDATOR.validate(request))
        .anyMatch(v -> v.getPropertyPath().toString().equals("eventType"));
  }

  @ParameterizedTest
  @ValueSource(strings = {"order.created", "order-created", "order_created", "v2.order.created"})
  void givenSegmentsJoinedByOneSeparator_whenValidated_thenAccepted(String eventType)
      throws Exception {
    // Given
    CreateEventRequest request = new CreateEventRequest(eventType, objectData());

    // When / Then
    assertThat(VALIDATOR.validate(request)).isEmpty();
  }

  private static String eventTypeOfLength(int length) {
    // "order." followed by lower-case letters: one dot between two segments
    return "order." + "a".repeat(length - "order.".length());
  }

  private JsonNode objectData() throws Exception {
    return objectMapper.readTree("{\"orderId\":\"ord_123\"}");
  }

  @Test
  void rejectsArrayPayload() throws Exception {
    CreateEventRequest request =
        new CreateEventRequest("payment.succeeded", objectMapper.readTree("[1,2,3]"));
    assertThat(VALIDATOR.validate(request))
        .anyMatch(v -> v.getMessage().equals("must be a JSON object"));
  }
}
