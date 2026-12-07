package com.hookrelay.organization.api;

import com.fasterxml.jackson.annotation.JsonInclude;
import java.util.List;

/**
 * A page of members by joinedAt, then userId ({@code GET
 * /v1/console/organizations/{organizationId}/members}).
 *
 * @param members the page
 * @param nextCursor the cursor of the next page, or null on the last page
 */
@JsonInclude(JsonInclude.Include.ALWAYS)
public record MemberListResponse(List<MemberResponse> members, String nextCursor) {}
