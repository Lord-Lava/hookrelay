import 'server-only';

import { notFound } from 'next/navigation';
import { cache } from 'react';

import type { OrganizationView } from '#server/dal/organizations.ts';
import { load, loadOrganization } from '#server/dal/pages.ts';
import type { Loaded } from '#server/dal/pages.ts';
import { getProject } from '#server/dal/projects.ts';
import type { ProjectView } from '#server/dal/projects.ts';
import { currentPath } from '#server/dal/session.ts';

/**
 * The project pages' side of the DAL (Next.js adapters; docs/FRONTEND_PLAN.md section 6, F.5).
 * Project URLs have no organization segment (`/projects/[projectId]/…`): the shell takes the
 * organization from the project's `organizationId`, read from the console API on every render
 * (docs/design/dashboard.md section A, interpretations), never from a cookie or browser storage.
 */

export interface ProjectContext {
  readonly project: ProjectView;
  /** The project's organization with the caller's role in it. */
  readonly organization: OrganizationView;
}

const UUID = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i;

/** The project of the path: a UUID segment; anything else is "not found" without a backend call. */
export async function projectParam(params: Promise<{ readonly projectId: string }>): Promise<string> {
  const { projectId } = await params;
  if (!UUID.test(projectId)) {
    notFound();
  }
  return projectId.toLowerCase();
}

/**
 * The project of the path and its organization, once per render for the layout, the page and its
 * metadata. Another organization's project, an unknown one and one of a deactivated organization
 * are "not found" alike (the backend answers 404 for each).
 */
export const loadProjectContext = cache(async (projectId: string): Promise<Loaded<ProjectContext>> => {
  const project = await load((call) => getProject(call, projectId));
  if (project.kind !== 'ok') {
    return project;
  }
  const organization = await loadOrganization(project.value.organizationId);
  if (organization.kind !== 'ok') {
    return organization;
  }
  return { kind: 'ok', value: { project: project.value, organization: organization.value } };
});

const PROJECT_PATH = /^\/projects\/([0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12})(?:[/?]|$)/i;

/**
 * The project of the page a Server Action was posted to: the UUID segment of its path, never a
 * form field, a cookie or browser storage. Null when the path has none. The backend still
 * authorizes it through the caller's membership in the project's organization.
 */
export async function projectIdFromPath(): Promise<string | null> {
  const match = PROJECT_PATH.exec(await currentPath());
  return match?.[1]?.toLowerCase() ?? null;
}
