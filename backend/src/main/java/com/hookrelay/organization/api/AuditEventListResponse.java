package com.hookrelay.organization.api;

import com.fasterxml.jackson.annotation.JsonInclude;
import java.util.List;

/**
 * A page of the organization audit log, newest first ({@code GET
 * /v1/console/organizations/{organizationId}/audit-events}).
 *
 * @param events the page
 * @param nextCursor the cursor of the next page, or null on the last page
 */
@JsonInclude(JsonInclude.Include.ALWAYS)
public record AuditEventListResponse(List<AuditEventResponse> events, String nextCursor) {}
