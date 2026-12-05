package com.hookrelay.organization.api;

import com.fasterxml.jackson.annotation.JsonInclude;
import java.util.List;

/**
 * A page of open invitations, newest first ({@code GET
 * /v1/console/organizations/{organizationId}/invitations}).
 *
 * @param invitations the page
 * @param nextCursor the cursor of the next page, or null on the last page
 */
@JsonInclude(JsonInclude.Include.ALWAYS)
public record InvitationListResponse(List<InvitationResponse> invitations, String nextCursor) {}
