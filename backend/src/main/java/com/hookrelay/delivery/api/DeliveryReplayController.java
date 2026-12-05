package com.hookrelay.delivery.api;

import com.hookrelay.auth.ProjectIdentity;
import com.hookrelay.auth.TenantContext;
import com.hookrelay.common.IdempotencyKeys;
import com.hookrelay.common.InvalidRequestException;
import com.hookrelay.delivery.application.DeliveryReplayService;
import com.hookrelay.delivery.domain.ReplayResult;
import java.util.UUID;
import java.util.regex.Pattern;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;

/**
 * Manual replay of a dead-lettered delivery (ADR-020). The project and the actor (the request's API
 * key; a console user from step A.6) come from the authenticated tenant context, never from the
 * request itself. The {@code Idempotency-Key} header and the optional {@link ReplayRequest} body
 * are validated here, before any database access.
 */
@RestController
@RequestMapping("/v1/deliveries")
public class DeliveryReplayController {

  private static final Pattern REPLAY_KEY =
      Pattern.compile("[A-Za-z0-9._:-]{1," + IdempotencyKeys.MAX_LENGTH + "}");

  private final DeliveryReplayService replayService;

  public DeliveryReplayController(DeliveryReplayService replayService) {
    this.replayService = replayService;
  }

  /**
   * Opens a new cycle of a dead-lettered delivery with a fresh retry budget; earlier cycles and
   * attempts are kept. Repeating the request with the same {@code Idempotency-Key} and reason
   * returns the same cycle with {@code 200}.
   */
  @PostMapping("/{deliveryId}/replay")
  public ResponseEntity<ReplayResponse> replay(
      @PathVariable UUID deliveryId,
      @RequestHeader("Idempotency-Key") String idempotencyKey,
      @RequestBody(required = false) JsonNode body) {
    if (!REPLAY_KEY.matcher(idempotencyKey).matches()) {
      throw new InvalidRequestException(
          "Idempotency-Key must be 1-128 characters using letters, numbers, dot, underscore, colon or hyphen");
    }
    String reason = ReplayRequest.from(body).effectiveReason();
    ProjectIdentity identity = TenantContext.require();
    ReplayResult result =
        replayService.replay(
            identity.projectId(), deliveryId, identity.actor(), idempotencyKey, reason);
    return ResponseEntity.status(result.replayed() ? HttpStatus.ACCEPTED : HttpStatus.OK)
        .body(ReplayResponse.from(result));
  }
}
