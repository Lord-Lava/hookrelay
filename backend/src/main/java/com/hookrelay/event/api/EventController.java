package com.hookrelay.event.api;

import com.hookrelay.auth.TenantContext;
import com.hookrelay.event.application.EventIngestionService;
import com.hookrelay.event.application.EventIngestionService.AcceptedEvent;
import com.hookrelay.event.application.EventQueryService;
import jakarta.validation.Valid;
import java.util.UUID;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/v1/events")
public class EventController {
  private final EventIngestionService eventIngestionService;
  private final EventQueryService eventQueryService;

  public EventController(
      EventIngestionService eventIngestionService, EventQueryService eventQueryService) {
    this.eventIngestionService = eventIngestionService;
    this.eventQueryService = eventQueryService;
  }

  @PostMapping
  public ResponseEntity<AcceptedEventResponse> ingest(
      @Valid @RequestBody CreateEventRequest request,
      @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey) {
    AcceptedEvent accepted =
        eventIngestionService.accept(TenantContext.require().projectId(), request, idempotencyKey);

    AcceptedEventResponse body =
        new AcceptedEventResponse(accepted.eventId(), accepted.createdAt(), "ACCEPTED");
    return ResponseEntity.accepted()
        .header("Idempotent-Replayed", Boolean.toString(accepted.replayed()))
        .header(HttpHeaders.CACHE_CONTROL, "no-store")
        .body(body);
  }

  /**
   * One event of the authenticated project with its data (ADR-023); another project's event is a
   * {@code 404} like an unknown id. The response may carry customer payload, so it is never stored
   * by caches ({@code Cache-Control: no-store}).
   */
  @GetMapping("/{eventId}")
  public ResponseEntity<EventResponse> getEvent(@PathVariable UUID eventId) {
    UUID projectId = TenantContext.require().projectId();
    return ResponseEntity.ok()
        .cacheControl(CacheControl.noStore())
        .body(EventResponse.from(eventQueryService.find(projectId, eventId)));
  }
}
