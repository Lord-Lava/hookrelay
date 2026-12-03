package com.hookrelay.delivery.api;

import com.hookrelay.auth.TenantContext;
import com.hookrelay.delivery.application.DeliveryFilter;
import com.hookrelay.delivery.application.DeliveryQueryService;
import java.util.UUID;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * The delivery read API (ADR-023; decision D-12): deliveries, their attempts and cycles, and the
 * deliveries of one event, as keyset pages with opaque cursors. Dead letters are the {@code
 * status=DEAD_LETTERED} filter of the delivery list. The project always comes from the
 * authenticated request; an id of another project answers {@code 404} like an unknown one.
 *
 * <p>Thin by design: query parameters arrive as strings or UUIDs and are validated by {@link
 * DeliveryFilter} and {@link DeliveryQueryService}, which raise the {@code 400}s and {@code 404}s.
 */
@RestController
@RequestMapping("/v1")
public class DeliveryController {

  private final DeliveryQueryService deliveryQueries;

  public DeliveryController(DeliveryQueryService deliveryQueries) {
    this.deliveryQueries = deliveryQueries;
  }

  /** The project's deliveries, newest first, optionally filtered. */
  @GetMapping("/deliveries")
  public ResponseEntity<DeliveryListResponse> listDeliveries(
      @RequestParam(required = false) String status,
      @RequestParam(required = false) UUID endpointId,
      @RequestParam(required = false) UUID eventId,
      @RequestParam(required = false) String createdAfter,
      @RequestParam(required = false) String createdBefore,
      @RequestParam(required = false) Integer limit,
      @RequestParam(required = false) String cursor) {
    UUID projectId = TenantContext.require().projectId();
    DeliveryFilter filter =
        DeliveryFilter.parse(status, endpointId, eventId, createdAfter, createdBefore);
    return ResponseEntity.ok(
        DeliveryListResponse.from(deliveryQueries.deliveries(projectId, filter, limit, cursor)));
  }

  @GetMapping("/deliveries/{deliveryId}")
  public ResponseEntity<DeliveryResponse> getDelivery(@PathVariable UUID deliveryId) {
    UUID projectId = TenantContext.require().projectId();
    return ResponseEntity.ok(
        DeliveryResponse.from(deliveryQueries.delivery(projectId, deliveryId)));
  }

  /** The delivery's attempts across all its cycles, by ascending attempt number. */
  @GetMapping("/deliveries/{deliveryId}/attempts")
  public ResponseEntity<DeliveryAttemptListResponse> listAttempts(
      @PathVariable UUID deliveryId,
      @RequestParam(required = false) Integer limit,
      @RequestParam(required = false) String cursor) {
    UUID projectId = TenantContext.require().projectId();
    return ResponseEntity.ok(
        DeliveryAttemptListResponse.from(
            deliveryQueries.attempts(projectId, deliveryId, limit, cursor)));
  }

  /** The delivery's cycles, by ascending cycle number (cycle 0 is the fan-out). */
  @GetMapping("/deliveries/{deliveryId}/cycles")
  public ResponseEntity<DeliveryCycleListResponse> listCycles(
      @PathVariable UUID deliveryId,
      @RequestParam(required = false) Integer limit,
      @RequestParam(required = false) String cursor) {
    UUID projectId = TenantContext.require().projectId();
    return ResponseEntity.ok(
        DeliveryCycleListResponse.from(
            deliveryQueries.cycles(projectId, deliveryId, limit, cursor)));
  }

  /** The deliveries of one event of the project, newest first; the way to find delivery ids. */
  @GetMapping("/events/{eventId}/deliveries")
  public ResponseEntity<DeliveryListResponse> listEventDeliveries(
      @PathVariable UUID eventId,
      @RequestParam(required = false) String status,
      @RequestParam(required = false) Integer limit,
      @RequestParam(required = false) String cursor) {
    UUID projectId = TenantContext.require().projectId();
    return ResponseEntity.ok(
        DeliveryListResponse.from(
            deliveryQueries.eventDeliveries(projectId, eventId, status, limit, cursor)));
  }
}
