package com.hookrelay.auth.apikey.api;

import static com.hookrelay.console.ConsolePermission.Scope.PROJECT;

import com.hookrelay.auth.apikey.ApiKey;
import com.hookrelay.auth.apikey.ApiKeyManagementService;
import com.hookrelay.auth.apikey.ApiKeyManagementService.CreatedApiKey;
import com.hookrelay.common.pagination.Page;
import com.hookrelay.console.ConsoleCaller;
import com.hookrelay.console.ConsoleContext;
import com.hookrelay.console.ConsolePermission;
import com.hookrelay.console.Permission;
import java.util.UUID;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBooleanProperty;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * API keys of a project through the console ({@code docs/AUTH_PLAN.md} step A.5, F; ADR-031
 * amendment): list (metadata only), create (the secret shown once, {@code Cache-Control: no-store})
 * and revoke. Listing needs {@code API_KEY_READ} (every member), creating and revoking {@code
 * API_KEY_MANAGE} (owner, admin, developer). The project is the one {@code
 * ConsolePermissionInterceptor} authorized ({@link ConsoleCaller#projectId()}), never the raw path
 * value or a body field. Depends only on {@code console.ConsolePermission}, {@code ConsoleContext}
 * and {@code auth.apikey}, never on {@code organization} (Section 5.11). Exists only with {@code
 * hookrelay.console.enabled}.
 */
@RestController
@RequestMapping("/v1/console/projects/{projectId}/api-keys")
@ConditionalOnBooleanProperty("hookrelay.console.enabled")
public class ApiKeyConsoleController {

  private final ApiKeyManagementService keys;

  public ApiKeyConsoleController(ApiKeyManagementService keys) {
    this.keys = keys;
  }

  /** A page of the project's keys, newest first; active keys only unless {@code includeRevoked}. */
  @GetMapping
  @ConsolePermission(value = Permission.API_KEY_READ, scope = PROJECT)
  public ResponseEntity<ApiKeyListResponse> list(
      @RequestParam(defaultValue = "false") boolean includeRevoked,
      @RequestParam(required = false) Integer limit,
      @RequestParam(required = false) String cursor) {
    Page<ApiKey> page =
        keys.list(ConsoleContext.require().projectId(), includeRevoked, limit, cursor);
    return ResponseEntity.ok()
        .cacheControl(CacheControl.noStore())
        .body(
            new ApiKeyListResponse(
                page.items().stream().map(ApiKeyResponse::of).toList(), page.nextCursor()));
  }

  /** Creates a key; the response holds the only copy of its secret. */
  @PostMapping
  @ConsolePermission(value = Permission.API_KEY_MANAGE, scope = PROJECT)
  public ResponseEntity<CreatedApiKeyResponse> create(@RequestBody ApiKeyRequest body) {
    String name = body.validatedName();
    ConsoleCaller caller = ConsoleContext.require();
    CreatedApiKey created = keys.create(caller.organizationId(), caller.projectId(), name);
    return ResponseEntity.status(HttpStatus.CREATED)
        .cacheControl(CacheControl.noStore())
        .body(new CreatedApiKeyResponse(ApiKeyResponse.of(created.apiKey()), created.secret()));
  }

  /** Revokes a key; a key that is revoked already answers the same. */
  @DeleteMapping("/{apiKeyId}")
  @ConsolePermission(value = Permission.API_KEY_MANAGE, scope = PROJECT)
  public ResponseEntity<Void> revoke(@PathVariable UUID apiKeyId) {
    ConsoleCaller caller = ConsoleContext.require();
    keys.revoke(caller.organizationId(), caller.projectId(), apiKeyId);
    return ResponseEntity.noContent().cacheControl(CacheControl.noStore()).build();
  }
}
