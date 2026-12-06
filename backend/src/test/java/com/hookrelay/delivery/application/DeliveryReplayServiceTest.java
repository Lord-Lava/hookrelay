package com.hookrelay.delivery.application;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.hookrelay.auth.ApiKeyActor;
import com.hookrelay.delivery.domain.Delivery;
import com.hookrelay.delivery.repository.DeliveryStore;
import com.hookrelay.endpoint.application.EndpointNotFoundException;
import com.hookrelay.endpoint.application.EndpointService;
import com.hookrelay.endpoint.domain.WebhookEndpoint;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Pure unit tests for the replay preflight of {@link DeliveryReplayService}: an endpoint deleted at
 * any point of the preflight makes the replay answer "delivery not found" (the documented 404),
 * before the replay quota is charged or a transaction opens.
 */
@ExtendWith(MockitoExtension.class)
class DeliveryReplayServiceTest {

  private static final UUID PROJECT = UUID.fromString("11111111-1111-4111-8111-111111111111");
  private static final UUID DELIVERY = UUID.fromString("22222222-2222-4222-8222-222222222222");
  private static final UUID ENDPOINT = UUID.fromString("33333333-3333-4333-8333-333333333333");
  private static final ApiKeyActor API_KEY =
      new ApiKeyActor(UUID.fromString("44444444-4444-4444-8444-444444444444"));

  @Mock private DeliveryStore deliveryStore;
  @Mock private EndpointService endpointService;
  @Mock private ReplayAdmissionLimiter replayLimiter;
  @Mock private DeliveryPolicyProvider policyProvider;
  @Mock private TransactionTemplate transactions;

  @InjectMocks private DeliveryReplayService service;

  @BeforeEach
  void setUp() {
    Delivery delivery = mock(Delivery.class);
    when(delivery.endpointId()).thenReturn(ENDPOINT);
    when(deliveryStore.find(PROJECT, DELIVERY)).thenReturn(Optional.of(delivery));
  }

  // ==================== DELETED ENDPOINT TESTS ====================

  @Test
  void givenEndpointDeletedBeforePreflight_whenReplay_thenDeliveryNotFoundAndNothingCharged() {
    // Given
    when(endpointService.getEndpoint(ENDPOINT, PROJECT))
        .thenThrow(new EndpointNotFoundException("Endpoint not found: " + ENDPOINT));

    // When & Then
    assertThatThrownBy(() -> service.replay(PROJECT, DELIVERY, API_KEY, "key", "reason"))
        .isExactlyInstanceOf(DeliveryNotFoundException.class)
        .hasMessage("Delivery not found");
    verifyNoInteractions(replayLimiter, policyProvider, transactions);
  }

  @Test
  void
      givenEndpointDeletedBetweenEndpointAndSecretReads_whenReplay_thenDeliveryNotFoundAndNothingCharged() {
    // Given: the endpoint is still there when it is read, and gone when its secret is read
    when(endpointService.getEndpoint(ENDPOINT, PROJECT)).thenReturn(enabledEndpoint());
    when(endpointService.getSigningSecret(ENDPOINT, PROJECT))
        .thenThrow(new EndpointNotFoundException("Endpoint not found: " + ENDPOINT));

    // When & Then
    assertThatThrownBy(() -> service.replay(PROJECT, DELIVERY, API_KEY, "key", "reason"))
        .isExactlyInstanceOf(DeliveryNotFoundException.class)
        .hasMessage("Delivery not found");
    verifyNoInteractions(replayLimiter, policyProvider, transactions);
  }

  private static WebhookEndpoint enabledEndpoint() {
    return WebhookEndpoint.builder()
        .id(ENDPOINT)
        .projectId(PROJECT)
        .url("https://receiver.example.com/hook")
        .enabled(true)
        .build();
  }
}
