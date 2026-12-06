package com.hookrelay.organization.application;

import com.hookrelay.auth.ApiKeyFormat;
import com.hookrelay.common.logging.LogContext;
import com.hookrelay.common.pagination.KeysetCursor;
import com.hookrelay.common.pagination.KeysetCursor.TimeIdPosition;
import com.hookrelay.common.pagination.Page;
import com.hookrelay.common.pagination.PageLimits;
import com.hookrelay.console.ConsoleContext;
import com.hookrelay.organization.domain.AuditAction;
import com.hookrelay.organization.domain.AuditActor;
import com.hookrelay.organization.domain.AuditEvent;
import com.hookrelay.organization.domain.AuditTargetType;
import com.hookrelay.organization.repository.OrganizationAuditRepository;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.UUID;
import java.util.regex.Pattern;
import org.slf4j.MDC;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import tools.jackson.databind.ObjectMapper;

/**
 * Writes the organization audit log ({@code docs/AUTH_PLAN.md} step A.3, H.5; ADR-031): one row per
 * console mutation, in the mutation's own transaction, so the row commits or rolls back with it. A
 * call outside a transaction is refused ({@link IllegalStateException}), like {@code
 * DeliveryStoreEndpointDeliveryHooks}.
 *
 * <p>The actor is the console request's user ({@link ConsoleContext}), or an explicit operator or
 * system actor; the request ID comes from the MDC. {@code details} is checked against the action's
 * allowlist ({@link AuditAction#detailKeys()}) and each value must be a short lower-case token (a
 * role or a fixed reason), except {@value AuditAction#KEY_PREFIX}, which must be an API key's
 * public prefix ({@link ApiKeyFormat#PREFIX}, step A.5); so no free text from a request, name,
 * email, secret, token, raw key or payload is ever stored. The object is at most {@value
 * #MAX_DETAILS_BYTES} bytes, as the table's CHECK requires.
 *
 * <p>The log is read newest first in keyset pages ({@link #page}, H.6) whose cursor is bound to the
 * organization and the project filter.
 */
public class OrganizationAuditService {

  private static final String CURSOR_KIND = "audit";

  /** Largest {@code details} object, in UTF-8 bytes of its JSON text. */
  static final int MAX_DETAILS_BYTES = 2048;

  /** Longest stored request ID ({@code organization_audit_events.request_id}). */
  static final int MAX_REQUEST_ID_LENGTH = 64;

  /**
   * A details value: a lower-case token such as {@code admin} or {@code legacy-owner-assignment}.
   */
  private static final Pattern DETAIL_VALUE = Pattern.compile("[a-z0-9]+(?:[-_][a-z0-9]+)*");

  private static final int MAX_DETAIL_VALUE_LENGTH = 64;

  /** Details keys whose values have their own form instead of {@link #DETAIL_VALUE}. */
  private static final Map<String, Pattern> VALUE_FORMS =
      Map.of(AuditAction.KEY_PREFIX, ApiKeyFormat.PREFIX);

  private final OrganizationAuditRepository repository;
  private final ObjectMapper mapper;

  public OrganizationAuditService(OrganizationAuditRepository repository, ObjectMapper mapper) {
    this.repository = repository;
    this.mapper = mapper;
  }

  /**
   * Records a mutation of the console request's user.
   *
   * @param projectId the project the action concerns, or null; it must belong to {@code
   *     organizationId} (composite foreign key)
   * @param targetId the target, or null
   * @param details the allowlisted details; empty for none
   * @throws IllegalStateException outside a transaction or outside a console request
   */
  public void record(
      UUID organizationId,
      UUID projectId,
      AuditAction action,
      AuditTargetType targetType,
      UUID targetId,
      Map<String, String> details) {
    requireActiveTransaction();
    record(
        AuditActor.user(ConsoleContext.require().userId()),
        organizationId,
        projectId,
        action,
        targetType,
        targetId,
        details);
  }

  /**
   * Records a mutation of an explicit actor (an operator procedure or a system job).
   *
   * @throws IllegalStateException outside a transaction
   */
  public void record(
      AuditActor actor,
      UUID organizationId,
      UUID projectId,
      AuditAction action,
      AuditTargetType targetType,
      UUID targetId,
      Map<String, String> details) {
    requireActiveTransaction();
    Objects.requireNonNull(actor, "actor");
    Objects.requireNonNull(organizationId, "organizationId");
    Objects.requireNonNull(action, "action");
    Objects.requireNonNull(targetType, "targetType");
    repository.insert(
        UUID.randomUUID(),
        organizationId,
        projectId,
        actor,
        action,
        targetType,
        targetId,
        detailsJson(action, details),
        requestId());
  }

  /**
   * One page of the organization's audit log, newest first by {@code (created_at, id)}, optionally
   * narrowed to one project (a project of another organization matches nothing).
   *
   * @throws com.hookrelay.common.pagination.InvalidCursorException for a cursor of another
   *     organization, project filter or list, or a malformed one
   */
  public Page<AuditEvent> page(UUID organizationId, UUID projectId, Integer limit, String cursor) {
    int size = PageLimits.limit(limit);
    String scope = KeysetCursor.scope(CURSOR_KIND, organizationId, projectId);
    TimeIdPosition before = cursor == null ? null : KeysetCursor.decodeTimeId(cursor, scope);
    List<AuditEvent> rows = repository.page(organizationId, projectId, before, size + 1);
    if (rows.size() <= size) {
      return new Page<>(rows, null);
    }
    List<AuditEvent> items = rows.subList(0, size);
    AuditEvent last = items.getLast();
    return new Page<>(
        items, KeysetCursor.encode(new TimeIdPosition(last.createdAt(), last.id()), scope));
  }

  /** The details as JSON text, keys sorted, after the allowlist and value checks. */
  String detailsJson(AuditAction action, Map<String, String> details) {
    Objects.requireNonNull(details, "details");
    for (Map.Entry<String, String> entry : details.entrySet()) {
      if (!action.detailKeys().contains(entry.getKey())) {
        throw new IllegalArgumentException(
            "Audit details key " + entry.getKey() + " is not allowed for " + action);
      }
      String value = entry.getValue();
      Pattern form = VALUE_FORMS.getOrDefault(entry.getKey(), DETAIL_VALUE);
      if (value == null
          || value.length() > MAX_DETAIL_VALUE_LENGTH
          || !form.matcher(value).matches()) {
        throw new IllegalArgumentException(
            "Audit details value of " + entry.getKey() + " does not have the allowed form");
      }
    }
    String json = mapper.writeValueAsString(new TreeMap<>(details));
    if (json.getBytes(StandardCharsets.UTF_8).length > MAX_DETAILS_BYTES) {
      throw new IllegalArgumentException("Audit details exceed " + MAX_DETAILS_BYTES + " bytes");
    }
    return json;
  }

  /** The request's correlation ID from the MDC, or null outside a request. */
  private static String requestId() {
    String requestId = MDC.get(LogContext.REQUEST_ID);
    return requestId == null || requestId.length() > MAX_REQUEST_ID_LENGTH ? null : requestId;
  }

  private static void requireActiveTransaction() {
    if (!TransactionSynchronizationManager.isActualTransactionActive()) {
      throw new IllegalStateException(
          "An organization audit row must be written in its mutation's transaction");
    }
  }
}
