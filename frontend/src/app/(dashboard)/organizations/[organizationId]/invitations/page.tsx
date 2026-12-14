import { MailPlus } from 'lucide-react';
import type { Metadata } from 'next';

import { EmptyState } from '#components/EmptyState/EmptyState.tsx';
import { InvitationForm } from '#components/InvitationForm/InvitationForm.tsx';
import { InvitationTable } from '#components/InvitationTable/InvitationTable.tsx';
import { KeysetPager } from '#components/KeysetPager/KeysetPager.tsx';
import { PageHeader } from '#components/PageHeader/PageHeader.tsx';
import { ForbiddenView, PageProblemView } from '#components/ProblemView/ProblemView.tsx';
import { CURSOR_PATTERN } from '#server/backend/client.ts';
import { INVITATION_PAGE_LIMIT, listInvitations } from '#server/dal/invitations.ts';
import { load, loadOrganization, organizationParam } from '#server/dal/pages.ts';
import { can, canResendInvitation, canRevokeInvitation, invitableRoles } from '#server/permissions.ts';

import { createInvitationAction, revokeInvitationAction } from './actions.ts';
import styles from './invitations.module.css';

type Props = {
  readonly params: Promise<{ organizationId: string }>;
  readonly searchParams: Promise<Record<string, string | string[] | undefined>>;
};

export async function generateMetadata({ params }: Props): Promise<Metadata> {
  const loaded = await loadOrganization(await organizationParam(params));
  return { title: loaded.kind === 'ok' ? `Invitations · ${loaded.value.name}` : 'Invitations' };
}

/**
 * Invitations (docs/FRONTEND_PLAN.md section 6, design E.7; INVITATION_MANAGE, owners and admins
 * within the rank rule): the form, whose accept link is shown once, and the open invitations as
 * keyset pages of 50 with revocation. Developers and viewers have no sidebar item; a typed URL
 * shows the permission page without a backend call.
 */
export default async function InvitationsPage({ params, searchParams }: Props) {
  const organizationId = await organizationParam(params);
  const loadedOrganization = await loadOrganization(organizationId);
  if (loadedOrganization.kind !== 'ok') {
    return null;
  }
  const organization = loadedOrganization.value;
  const base = `/organizations/${organization.id}`;
  const path = `${base}/invitations`;
  if (!can(organization.role, 'INVITATION_MANAGE')) {
    return <ForbiddenView organizationName={organization.name} back={{ href: `${base}/members`, label: 'Members' }} />;
  }
  const query = await searchParams;
  const cursor = typeof query['cursor'] === 'string' ? query['cursor'] : undefined;
  const header = <PageHeader title="Invitations" crumbs={[{ label: organization.name, href: base }, { label: 'Invitations' }]} />;
  const firstPageHref = `${path}?limit=${INVITATION_PAGE_LIMIT}`;
  if (cursor !== undefined && !CURSOR_PATTERN.test(cursor)) {
    return (
      <>
        {header}
        <PageProblemView headingLevel={2} problem={{ kind: 'invalid-cursor' }} requestId="" retryHref={path} firstPageHref={firstPageHref} />
      </>
    );
  }
  const loaded = await load((call) => listInvitations(call, organization.id, { limit: INVITATION_PAGE_LIMIT, cursor }));
  return (
    <>
      {header}
      <section aria-labelledby="invite-someone" className={styles['section']}>
        <h2 id="invite-someone">Invite someone</h2>
        <InvitationForm action={createInvitationAction} roles={invitableRoles(organization.role)} />
      </section>
      <section aria-label="Open invitations" className={styles['section']}>
        {loaded.kind === 'problem' ? (
          <PageProblemView
            headingLevel={2}
            problem={loaded.problem}
            requestId={loaded.requestId}
            retryHref={path}
            firstPageHref={firstPageHref}
            organizationName={organization.name}
          />
        ) : (
          <>
            {/* One InvitationTable whether or not the list is empty, so its status message stays
                when the last invitation is revoked and the empty state replaces the table. */}
            <InvitationTable
              revoke={revokeInvitationAction}
              resend={createInvitationAction}
              rows={loaded.value.invitations.map((invitation) => ({
                id: invitation.id,
                email: invitation.email,
                role: invitation.role,
                status: invitation.status,
                createdByEmail: invitation.createdByEmail,
                expiresAt: invitation.expiresAt,
                delivery: invitation.delivery,
                revocable: canRevokeInvitation(organization.role, invitation.role),
                resendable: canResendInvitation(organization.role, invitation.role),
              }))}
              {...(cursor === undefined
                ? { empty: <EmptyState icon={MailPlus} title="No open invitations" text="No open invitations. Invite someone above." /> }
                : {})}
            />
            {loaded.value.invitations.length === 0 && cursor === undefined ? null : (
              <KeysetPager
                label="Pagination"
                path={path}
                limit={INVITATION_PAGE_LIMIT}
                cursor={cursor}
                nextCursor={loaded.value.nextCursor}
                summary={`Showing ${loaded.value.invitations.length} ${loaded.value.invitations.length === 1 ? 'invitation' : 'invitations'}`}
              />
            )}
          </>
        )}
      </section>
    </>
  );
}
