package com.hookrelay.endpoint.api;

import static com.hookrelay.console.ConsolePermission.Scope.PROJECT;

import com.hookrelay.console.ConsolePermission;
import com.hookrelay.console.Permission;
import jakarta.validation.Valid;
import java.util.UUID;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBooleanProperty;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * The console mirror of {@link EndpointController} ({@code docs/AUTH_PLAN.md} step A.6): the same
 * endpoint operations under {@code /v1/console/projects/{projectId}/endpoints}, with the same
 * request and response DTOs, validation, query parameters and status codes. Each method declares
 * the twin's parameters, so binding and validation are the twin's, and then runs the twin's handler
 * method, so the two cannot drift apart. The project is the one {@code
 * ConsolePermissionInterceptor} authorized and set in {@code TenantContext}, which the twin reads;
 * the {@code projectId} path variable is consumed by the interceptor only. Reading needs {@code
 * ENDPOINT_READ} (every member), every change {@code ENDPOINT_WRITE} (owner, admin, developer); a
 * change is checked again under the organization's row lock and audited by {@code
 * EndpointMutationListener}. Signing secrets of creation and rotation are returned exactly as the
 * machine API returns them (ADR-015). Exists only with {@code hookrelay.console.enabled}.
 */
@RestController
@RequestMapping("/v1/console/projects/{projectId}/endpoints")
@ConditionalOnBooleanProperty("hookrelay.console.enabled")
public class ConsoleEndpointController {

  private final EndpointController twin;

  public ConsoleEndpointController(EndpointController twin) {
    this.twin = twin;
  }

  @PostMapping
  @ConsolePermission(value = Permission.ENDPOINT_WRITE, scope = PROJECT)
  public ResponseEntity<CreatedEndpointResponse> createEndpoint(
      @RequestBody @Valid EndpointCreateRequest request) {
    return twin.createEndpoint(request);
  }

  @GetMapping
  @ConsolePermission(value = Permission.ENDPOINT_READ, scope = PROJECT)
  public ResponseEntity<EndpointListResponse> listEndpoints(
      @RequestParam(defaultValue = "0") int page, @RequestParam(defaultValue = "20") int size) {
    return twin.listEndpoints(page, size);
  }

  @GetMapping("/{endpointId}")
  @ConsolePermission(value = Permission.ENDPOINT_READ, scope = PROJECT)
  public ResponseEntity<EndpointResponse> getEndpoint(@PathVariable UUID endpointId) {
    return twin.getEndpoint(endpointId);
  }

  @PatchMapping("/{endpointId}")
  @ConsolePermission(value = Permission.ENDPOINT_WRITE, scope = PROJECT)
  public ResponseEntity<EndpointResponse> updateEndpoint(
      @PathVariable UUID endpointId, @RequestBody @Valid EndpointUpdateRequest request) {
    return twin.updateEndpoint(endpointId, request);
  }

  @PostMapping("/{endpointId}/enable")
  @ConsolePermission(value = Permission.ENDPOINT_WRITE, scope = PROJECT)
  public ResponseEntity<Void> enableEndpoint(@PathVariable UUID endpointId) {
    return twin.enableEndpoint(endpointId);
  }

  @PostMapping("/{endpointId}/disable")
  @ConsolePermission(value = Permission.ENDPOINT_WRITE, scope = PROJECT)
  public ResponseEntity<Void> disableEndpoint(@PathVariable UUID endpointId) {
    return twin.disableEndpoint(endpointId);
  }

  @DeleteMapping("/{endpointId}")
  @ConsolePermission(value = Permission.ENDPOINT_WRITE, scope = PROJECT)
  public ResponseEntity<Void> deleteEndpoint(@PathVariable UUID endpointId) {
    return twin.deleteEndpoint(endpointId);
  }

  @PostMapping("/{endpointId}/rotate-secret")
  @ConsolePermission(value = Permission.ENDPOINT_WRITE, scope = PROJECT)
  public ResponseEntity<RotateSecretResponse> rotateSecret(@PathVariable UUID endpointId) {
    return twin.rotateSecret(endpointId);
  }
}
