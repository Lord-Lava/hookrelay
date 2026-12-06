package com.hookrelay.project.api;

import java.util.List;

/**
 * The projects of an organization ({@code docs/openapi.yaml} schema {@code ProjectList}).
 *
 * @param projects by name, environment and ID, at most {@code
 *     hookrelay.console.projects.max-per-organization}
 */
public record ProjectListResponse(List<ProjectResponse> projects) {}
