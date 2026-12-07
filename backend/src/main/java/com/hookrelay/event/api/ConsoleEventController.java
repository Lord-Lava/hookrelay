package com.hookrelay.event.api;

import static com.hookrelay.console.ConsolePermission.Scope.PROJECT;

import com.hookrelay.console.ConsolePermission;
import com.hookrelay.console.Permission;
import java.util.UUID;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBooleanProperty;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * The console mirror of {@link EventController}'s read ({@code docs/AUTH_PLAN.md} step A.6): {@code
 * GET /v1/console/projects/{projectId}/events/{eventId}} declares the twin's parameter and runs the
 * twin's handler method, so the event and its data are returned exactly as the machine API returns
 * them. It needs {@code EVENT_READ} (every member). The console has no ingestion route (a "send
 * test event" is open question Q-A09). Exists only with {@code hookrelay.console.enabled}.
 */
@RestController
@RequestMapping("/v1/console/projects/{projectId}/events")
@ConditionalOnBooleanProperty("hookrelay.console.enabled")
public class ConsoleEventController {

  private final EventController twin;

  public ConsoleEventController(EventController twin) {
    this.twin = twin;
  }

  @GetMapping("/{eventId}")
  @ConsolePermission(value = Permission.EVENT_READ, scope = PROJECT)
  public ResponseEntity<EventResponse> getEvent(@PathVariable UUID eventId) {
    return twin.getEvent(eventId);
  }
}
