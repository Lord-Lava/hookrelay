import type { ReactNode } from 'react';

import { AppShell } from '#components/AppShell/AppShell.tsx';
import { PageProblemView } from '#components/ProblemView/ProblemView.tsx';
import { orNotFound } from '#server/dal/pages.ts';
import { loadProjectContext, projectParam } from '#server/dal/project-pages.ts';
import { getCurrentUser } from '#server/dal/session.ts';
import { shellProps } from '#server/shell.ts';

/**
 * The shell of a project's pages (docs/design/dashboard.md D.1, E.10 to E.12). Project URLs carry
 * no organization segment: the organization is the project's own `organizationId`, read from the
 * console API with the project on every render, never a cookie or browser storage. Another
 * organization's project, an unknown one and one of a deactivated organization are "not found".
 */
export default async function ProjectLayout({
  children,
  params,
}: Readonly<{ children: ReactNode; params: Promise<{ projectId: string }> }>) {
  const projectId = await projectParam(params);
  const [user, loaded] = await Promise.all([getCurrentUser(), loadProjectContext(projectId)]);
  orNotFound(loaded);
  if (loaded.kind === 'problem') {
    return (
      <AppShell {...shellProps(user, null)}>
        <PageProblemView problem={loaded.problem} requestId={loaded.requestId} retryHref={`/projects/${projectId}`} />
      </AppShell>
    );
  }
  const { organization, project } = loaded.value;
  return <AppShell {...shellProps(user, organization, project)}>{children}</AppShell>;
}
