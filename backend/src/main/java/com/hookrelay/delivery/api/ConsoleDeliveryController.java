package com.hookrelay.delivery.api;

import static com.hookrelay.console.ConsolePermission.Scope.PROJECT;

import com.hookrelay.console.ConsolePermission;
import com.hookrelay.console.Permission;
import java.util.UUID;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBooleanProperty;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * The console mirror of {@link DeliveryController} ({@code docs/AUTH_PLAN.md} step A.6), one to one
 * under {@code /v1/console/projects/{projectId}}: the deliveries, their attempts and cycles, and
 * the deliveries of one event, with the twin's query parameters, cursors and pages. Each method
 * declares the twin's parameters and runs the twin's handler method, so a console page is the
 * machine page for the same project and query. Every route needs {@code DELIVERY_READ} (every
 * member). The project is the one {@code ConsolePermissionInterceptor} authorized; the {@code
 * projectId} path variable is consumed by the interceptor only, so a cursor is bound to the same
 * project as on the machine API. Exists only with {@code hookrelay.console.enabled}.
 */
@RestController
@RequestMapping("/v1/console/projects/{projectId}")
@ConditionalOnBooleanProperty("hookrelay.console.enabled")
public class ConsoleDeliveryController {

  private final DeliveryController twin;

  public ConsoleDeliveryController(DeliveryController twin) {
    this.twin = twin;
  }

  @GetMapping("/deliveries")
  @ConsolePermission(value = Permission.DELIVERY_READ, scope = PROJECT)
  public ResponseEntity<DeliveryListResponse> listDeliveries(
      @RequestParam(required = false) String status,
      @RequestParam(required = false) UUID endpointId,
      @RequestParam(required = false) UUID eventId,
      @RequestParam(required = false) String createdAfter,
      @RequestParam(required = false) String createdBefore,
      @RequestParam(required = false) Integer limit,
      @RequestParam(required = false) String cursor) {
    return twin.listDeliveries(
        status, endpointId, eventId, createdAfter, createdBefore, limit, cursor);
  }

  @GetMapping("/deliveries/{deliveryId}")
  @ConsolePermission(value = Permission.DELIVERY_READ, scope = PROJECT)
  public ResponseEntity<DeliveryResponse> getDelivery(@PathVariable UUID deliveryId) {
    return twin.getDelivery(deliveryId);
  }

  @GetMapping("/deliveries/{deliveryId}/attempts")
  @ConsolePermission(value = Permission.DELIVERY_READ, scope = PROJECT)
  public ResponseEntity<DeliveryAttemptListResponse> listAttempts(
      @PathVariable UUID deliveryId,
      @RequestParam(required = false) Integer limit,
      @RequestParam(required = false) String cursor) {
    return twin.listAttempts(deliveryId, limit, cursor);
  }

  @GetMapping("/deliveries/{deliveryId}/cycles")
  @ConsolePermission(value = Permission.DELIVERY_READ, scope = PROJECT)
  public ResponseEntity<DeliveryCycleListResponse> listCycles(
      @PathVariable UUID deliveryId,
      @RequestParam(required = false) Integer limit,
      @RequestParam(required = false) String cursor) {
    return twin.listCycles(deliveryId, limit, cursor);
  }

  @GetMapping("/events/{eventId}/deliveries")
  @ConsolePermission(value = Permission.DELIVERY_READ, scope = PROJECT)
  public ResponseEntity<DeliveryListResponse> listEventDeliveries(
      @PathVariable UUID eventId,
      @RequestParam(required = false) String status,
      @RequestParam(required = false) Integer limit,
      @RequestParam(required = false) String cursor) {
    return twin.listEventDeliveries(eventId, status, limit, cursor);
  }
}
