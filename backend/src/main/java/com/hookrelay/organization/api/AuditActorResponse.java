package com.hookrelay.organization.api;

import com.fasterxml.jackson.annotation.JsonInclude;
import java.util.UUID;

/**
 * Who performed an audited action ({@code docs/openapi.yaml} schema {@code AuditEvent}, {@code
 * actor}).
 *
 * @param type {@code USER}, {@code OPERATOR} or {@code SYSTEM}
 * @param userId the acting user, or null
 * @param email the acting user's stored email, or null (an operator, the system, or a user whose
 *     account deletion is pending or done, step A.7)
 */
@JsonInclude(JsonInclude.Include.ALWAYS)
public record AuditActorResponse(String type, UUID userId, String email) {}
