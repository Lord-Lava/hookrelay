package com.hookrelay.endpoint.api;

import static com.hookrelay.console.ConsolePermission.Scope.PROJECT;

import com.hookrelay.console.ConsolePermission;
import com.hookrelay.console.Permission;
import java.util.UUID;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBooleanProperty;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * The console mirror of {@link EndpointSubscriptionController} ({@code docs/AUTH_PLAN.md} step
 * A.6), under {@code /v1/console/projects/{projectId}/endpoints}: each method declares the twin's
 * parameters and runs the twin's handler method, as {@link ConsoleEndpointController} does. Listing
 * needs {@code ENDPOINT_READ}, subscribing and unsubscribing {@code ENDPOINT_WRITE}. A valid event
 * type never needs percent-encoding; an encoded one is refused with the 400 "Request path is not
 * acceptable" before this controller runs, because console paths must be canonical (step A.2).
 * Exists only with {@code hookrelay.console.enabled}.
 */
@RestController
@RequestMapping("/v1/console/projects/{projectId}/endpoints")
@ConditionalOnBooleanProperty("hookrelay.console.enabled")
public class ConsoleEndpointSubscriptionController {

  private final EndpointSubscriptionController twin;

  public ConsoleEndpointSubscriptionController(EndpointSubscriptionController twin) {
    this.twin = twin;
  }

  @PutMapping("/{endpointId}/subscriptions/{eventType}")
  @ConsolePermission(value = Permission.ENDPOINT_WRITE, scope = PROJECT)
  public ResponseEntity<SubscriptionResponse> createOrUpdateSubscription(
      @PathVariable UUID endpointId, @PathVariable String eventType) {
    return twin.createOrUpdateSubscription(endpointId, eventType);
  }

  @DeleteMapping("/{endpointId}/subscriptions/{eventType}")
  @ConsolePermission(value = Permission.ENDPOINT_WRITE, scope = PROJECT)
  public ResponseEntity<Void> deleteSubscription(
      @PathVariable UUID endpointId, @PathVariable String eventType) {
    return twin.deleteSubscription(endpointId, eventType);
  }

  @GetMapping("/{endpointId}/subscriptions")
  @ConsolePermission(value = Permission.ENDPOINT_READ, scope = PROJECT)
  public ResponseEntity<SubscriptionListResponse> listSubscriptions(
      @PathVariable UUID endpointId,
      @RequestParam(defaultValue = "0") int page,
      @RequestParam(defaultValue = "20") int size) {
    return twin.listSubscriptions(endpointId, page, size);
  }
}
