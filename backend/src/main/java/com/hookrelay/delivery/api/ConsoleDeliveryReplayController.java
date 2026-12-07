package com.hookrelay.delivery.api;

import static com.hookrelay.console.ConsolePermission.Scope.PROJECT;

import com.hookrelay.console.ConsolePermission;
import com.hookrelay.console.Permission;
import java.util.UUID;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBooleanProperty;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;

/**
 * The console mirror of {@link DeliveryReplayController} ({@code docs/AUTH_PLAN.md} step A.6):
 * {@code POST /v1/console/projects/{projectId}/deliveries/{deliveryId}/replay} declares the twin's
 * parameters ({@code Idempotency-Key}, the optional {@link ReplayRequest} body) and runs the twin's
 * handler method. It needs {@code DELIVERY_REPLAY} (owner, admin, developer). The actor is the
 * console user ({@code UserActor}, set by {@code ConsolePermissionInterceptor} in {@code
 * TenantContext}), recorded on the new cycle and the replay audit row as {@code actor_user_id}
 * (step A.5); the replay quota of the project is charged as for a machine replay, because it
 * protects delivery capacity (ADR-020), and a new cycle is also recorded in the organization's
 * audit log. 202 for a new cycle, 200 for an idempotent repeat, which returns the original cycle
 * and writes nothing. Exists only with {@code hookrelay.console.enabled}.
 */
@RestController
@RequestMapping("/v1/console/projects/{projectId}/deliveries")
@ConditionalOnBooleanProperty("hookrelay.console.enabled")
public class ConsoleDeliveryReplayController {

  private final DeliveryReplayController twin;

  public ConsoleDeliveryReplayController(DeliveryReplayController twin) {
    this.twin = twin;
  }

  @PostMapping("/{deliveryId}/replay")
  @ConsolePermission(value = Permission.DELIVERY_REPLAY, scope = PROJECT)
  public ResponseEntity<ReplayResponse> replay(
      @PathVariable UUID deliveryId,
      @RequestHeader("Idempotency-Key") String idempotencyKey,
      @RequestBody(required = false) JsonNode body) {
    return twin.replay(deliveryId, idempotencyKey, body);
  }
}
