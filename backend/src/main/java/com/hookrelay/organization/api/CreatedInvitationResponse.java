package com.hookrelay.organization.api;

/**
 * The answer to an invitation's creation ({@code docs/openapi.yaml} schema {@code
 * CreatedInvitation}). Since E3 of {@code docs/EMAIL_PLAN.md} it holds no secret: the accept link
 * goes to the invitee by email only (decisions D-E05 and D-E20).
 *
 * @param invitation the new invitation, its email queued
 */
public record CreatedInvitationResponse(InvitationResponse invitation) {}
