package com.hookrelay.organization.api;

import com.fasterxml.jackson.annotation.JsonInclude;
import java.util.UUID;

/**
 * Who created an invitation ({@code docs/openapi.yaml} schema {@code Invitation}, {@code
 * createdBy}). Null values are sent as {@code null}.
 *
 * @param userId the inviting user
 * @param email the inviting user's stored email, or null (a user whose account deletion is pending
 *     or done, step A.7)
 */
@JsonInclude(JsonInclude.Include.ALWAYS)
public record InvitationCreatorResponse(UUID userId, String email) {}
