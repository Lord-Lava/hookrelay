import { KeyRound } from 'lucide-react';
import type { Metadata } from 'next';

import { ApiKeyTable } from '#components/ApiKeyTable/ApiKeyTable.tsx';
import { CreateApiKeyForm } from '#components/CreateApiKeyForm/CreateApiKeyForm.tsx';
import { EmptyState } from '#components/EmptyState/EmptyState.tsx';
import { KeysetPager } from '#components/KeysetPager/KeysetPager.tsx';
import Link from '#components/Link/Link.tsx';
import { PageHeader } from '#components/PageHeader/PageHeader.tsx';
import { PageStatusProvider, PageStatusRegion } from '#components/PageStatus/PageStatus.tsx';
import { PageProblemView } from '#components/ProblemView/ProblemView.tsx';
import { CURSOR_PATTERN } from '#server/backend/client.ts';
import { API_KEY_PAGE_LIMIT, listApiKeys } from '#server/dal/apiKeys.ts';
import { load } from '#server/dal/pages.ts';
import { loadProjectContext, projectParam } from '#server/dal/project-pages.ts';
import { can } from '#server/permissions.ts';

import styles from '../project.module.css';
import { createApiKeyAction, revokeApiKeyAction } from './actions.ts';

type Props = {
  readonly params: Promise<{ projectId: string }>;
  readonly searchParams: Promise<Record<string, string | string[] | undefined>>;
};

export async function generateMetadata({ params }: Props): Promise<Metadata> {
  const loaded = await loadProjectContext(await projectParam(params));
  return { title: loaded.kind === 'ok' ? `API keys · ${loaded.value.project.name} · ${loaded.value.organization.name}` : 'API keys' };
}

/**
 * API keys (docs/FRONTEND_PLAN.md section 6, design E.12; API_KEY_READ, every member; creating and
 * revoking: API_KEY_MANAGE, owners, admins and developers): the keys as keyset pages of 50, active
 * ones by default and every key with "Show revoked keys" (`includeRevoked=true`, a link). A new
 * key's secret is shown once, by the form, from its Server Action's result; this page never
 * renders it. Viewers get no create or revoke control (display only; the backend decides).
 */
export default async function ApiKeysPage({ params, searchParams }: Props) {
  const loadedProject = await loadProjectContext(await projectParam(params));
  if (loadedProject.kind !== 'ok') {
    return null;
  }
  const { organization, project } = loadedProject.value;
  const path = `/projects/${project.id}/api-keys`;
  const query = await searchParams;
  const cursor = typeof query['cursor'] === 'string' ? query['cursor'] : undefined;
  const includeRevoked = query['includeRevoked'] === 'true';
  const filters: Record<string, string> = includeRevoked ? { includeRevoked: 'true' } : {};
  const firstPageHref = `${path}?${new URLSearchParams({ limit: String(API_KEY_PAGE_LIMIT), ...filters }).toString()}`;
  const toggleHref = `${path}?${new URLSearchParams({ limit: String(API_KEY_PAGE_LIMIT), ...(includeRevoked ? {} : { includeRevoked: 'true' }) }).toString()}`;
  const canManage = can(organization.role, 'API_KEY_MANAGE');
  const title = 'API keys';
  const crumbs = [
    { label: organization.name, href: `/organizations/${organization.id}` },
    { label: project.name, href: `/projects/${project.id}` },
    { label: 'API keys' },
  ];
  if (cursor !== undefined && !CURSOR_PATTERN.test(cursor)) {
    return (
      <>
        <PageHeader title={title} crumbs={crumbs} />
        <PageProblemView problem={{ kind: 'invalid-cursor' }} requestId="" retryHref={path} firstPageHref={firstPageHref} headingLevel={2} />
      </>
    );
  }
  const loaded = await load((call) => listApiKeys(call, project.id, { limit: API_KEY_PAGE_LIMIT, cursor, includeRevoked }));
  // First use: the empty state replaces the table, below the status region and the revoked-keys
  // link (a project whose keys are all revoked lists none until that link is followed). The section
  // stays in both states, so a revocation's status message survives the switch to the empty state.
  const empty = loaded.kind === 'ok' && loaded.value.apiKeys.length === 0 && cursor === undefined;
  const list =
    loaded.kind === 'problem' ? (
      <PageProblemView
        problem={loaded.problem}
        requestId={loaded.requestId}
        retryHref={path}
        firstPageHref={firstPageHref}
        organizationName={organization.name}
        headingLevel={2}
      />
    ) : (
      <section aria-label="Keys" className={styles['section']}>
        <PageStatusRegion />
        <div className={styles['toolbar']}>
          <Link href={toggleHref}>{includeRevoked ? 'Hide revoked keys' : 'Show revoked keys'}</Link>
        </div>
        {empty ? null : (
          <>
            <ApiKeyTable
              canRevoke={canManage}
              revoke={revokeApiKeyAction}
              rows={loaded.value.apiKeys.map((key) => ({
                id: key.id,
                name: key.name,
                keyPrefix: key.keyPrefix,
                createdAt: key.createdAt,
                createdBy: key.createdBy,
                lastUsedAt: key.lastUsedAt,
                revokedAt: key.revokedAt,
                revokedBy: key.revokedBy,
              }))}
            />
            <p className={styles['note']}>Last used is accurate to about a minute.</p>
            <KeysetPager
              label="Pagination"
              path={path}
              limit={API_KEY_PAGE_LIMIT}
              cursor={cursor}
              nextCursor={loaded.value.nextCursor}
              filters={filters}
              summary={`Showing ${loaded.value.apiKeys.length} ${loaded.value.apiKeys.length === 1 ? 'API key' : 'API keys'}`}
            />
          </>
        )}
      </section>
    );
  if (canManage) {
    return (
      <PageStatusProvider>
        <CreateApiKeyForm title={title} crumbs={crumbs} action={createApiKeyAction} empty={empty}>
          {list}
        </CreateApiKeyForm>
      </PageStatusProvider>
    );
  }
  return (
    <PageStatusProvider>
      <PageHeader title={title} crumbs={crumbs} />
      {list}
      {empty ? (
        <EmptyState icon={KeyRound} title="No API keys yet" text="A key lets your services send events to this project. An owner, admin or developer can create one." />
      ) : null}
    </PageStatusProvider>
  );
}
