package com.hookrelay.organization.api;

import java.util.UUID;

/**
 * The answer to an acceptance ({@code docs/openapi.yaml} schema {@code InvitationAccepted}): the
 * organization joined and the role granted; the same again for a repeat by the same user.
 *
 * @param organizationId the organization joined
 * @param organizationName its name
 * @param role the role granted
 */
public record InvitationAcceptResponse(UUID organizationId, String organizationName, String role) {}
