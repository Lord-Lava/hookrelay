import 'server-only';

import type { Environment } from '#lib/environments.ts';
import { consolePath } from '#server/backend/client.ts';
import type { BackendResult } from '#server/backend/client.ts';
import { projectListSchema, projectSchema } from '#server/backend/schemas.ts';
import { mapResult } from '#server/dal/organizations.ts';
import type { ConsoleCaller } from '#server/dal/render.ts';

/**
 * Projects of the console API (docs/AUTH_PLAN.md A.5; docs/FRONTEND_PLAN.md section 6, F.5): the
 * organization's bounded list, one project, creation and rename. Paths are built from validated
 * UUIDs and fixed segments only; the DTOs are built field by field (section 5.4).
 */

export interface ProjectView {
  readonly id: string;
  /** The organization the shell of a project page shows (the URL has no organization segment). */
  readonly organizationId: string;
  readonly name: string;
  readonly environment: Environment;
  readonly createdAt: string;
}

function toView(project: ProjectView): ProjectView {
  return {
    id: project.id,
    organizationId: project.organizationId,
    name: project.name,
    environment: project.environment,
    createdAt: project.createdAt,
  };
}

/** `GET …/organizations/{id}/projects`: by name, then environment; bounded by the project limit. */
export async function listProjects(call: ConsoleCaller, organizationId: string): Promise<BackendResult<readonly ProjectView[]>> {
  const result = await call({
    method: 'GET',
    path: consolePath`/v1/console/organizations/${organizationId}/projects`,
    schema: projectListSchema,
  });
  return mapResult(result, (list) => list.projects.map(toView));
}

/** `GET /v1/console/projects/{id}`: 404 for an unknown ID and for another organization's project alike. */
export async function getProject(call: ConsoleCaller, projectId: string): Promise<BackendResult<ProjectView>> {
  const result = await call({
    method: 'GET',
    path: consolePath`/v1/console/projects/${projectId}`,
    schema: projectSchema,
  });
  return mapResult(result, toView);
}

/** `POST …/organizations/{id}/projects` (PROJECT_MANAGE): 409 when the name is taken in that environment or at the limit. */
export async function createProject(
  call: ConsoleCaller,
  organizationId: string,
  request: { readonly name: string; readonly environment: Environment },
): Promise<BackendResult<ProjectView>> {
  const result = await call({
    method: 'POST',
    path: consolePath`/v1/console/organizations/${organizationId}/projects`,
    body: { name: request.name, environment: request.environment },
    schema: projectSchema,
  });
  return mapResult(result, toView);
}

/** `PATCH /v1/console/projects/{id}` (PROJECT_MANAGE): the new name; the environment never changes. */
export async function renameProject(call: ConsoleCaller, projectId: string, name: string): Promise<BackendResult<ProjectView>> {
  const result = await call({
    method: 'PATCH',
    path: consolePath`/v1/console/projects/${projectId}`,
    body: { name },
    schema: projectSchema,
  });
  return mapResult(result, toView);
}
