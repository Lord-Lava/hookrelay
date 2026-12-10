import type { Metadata } from 'next';

import { KeysetPager } from '#components/KeysetPager/KeysetPager.tsx';
import { MemberTable } from '#components/MemberTable/MemberTable.tsx';
import type { MemberRow } from '#components/MemberTable/MemberTable.tsx';
import { PageHeader } from '#components/PageHeader/PageHeader.tsx';
import { PageProblemView } from '#components/ProblemView/ProblemView.tsx';
import { CURSOR_PATTERN } from '#server/backend/client.ts';
import { listMembers, MEMBER_PAGE_LIMIT } from '#server/dal/members.ts';
import type { MemberView } from '#server/dal/members.ts';
import type { OrganizationView } from '#server/dal/organizations.ts';
import { load, loadOrganization, organizationParam } from '#server/dal/pages.ts';
import { getCurrentUser } from '#server/dal/session.ts';
import { assignableRoles, canRemoveMember } from '#server/permissions.ts';

import { changeMemberRoleAction, leaveOrganizationAction, removeMemberAction } from './actions.ts';

type Props = {
  readonly params: Promise<{ organizationId: string }>;
  readonly searchParams: Promise<Record<string, string | string[] | undefined>>;
};

export async function generateMetadata({ params }: Props): Promise<Metadata> {
  const loaded = await loadOrganization(await organizationParam(params));
  return { title: loaded.kind === 'ok' ? `Members · ${loaded.value.name}` : 'Members' };
}

/** A display row: what the actor may do with the member, from the rank and self rules (display only). */
function toRow(member: MemberView, organization: OrganizationView, userId: string): MemberRow {
  const self = member.userId === userId;
  const name = member.email === null ? 'Deleted user' : (member.displayName ?? member.email);
  return {
    userId: member.userId,
    name,
    email: member.email,
    self,
    role: member.role,
    roleOptions: assignableRoles(organization.role, member.role, self),
    removable: !self && canRemoveMember(organization.role, member.role),
    joinedAt: member.joinedAt,
  };
}

function singleValue(value: string | string[] | undefined): string | undefined {
  return typeof value === 'string' ? value : undefined;
}

/**
 * Members (docs/FRONTEND_PLAN.md section 6, design E.6): keyset pages of 50 (`limit` always sent,
 * the cursor of the link passed on unchanged), role changes and removals within the rank rule,
 * and leaving. Every member may read the list (MEMBER_READ).
 */
export default async function MembersPage({ params, searchParams }: Props) {
  const organizationId = await organizationParam(params);
  const loadedOrganization = await loadOrganization(organizationId);
  if (loadedOrganization.kind !== 'ok') {
    return null;
  }
  const organization = loadedOrganization.value;
  const query = await searchParams;
  const cursor = singleValue(query['cursor']);
  const base = `/organizations/${organization.id}`;
  const path = `${base}/members`;
  const header = <PageHeader title="Members" crumbs={[{ label: organization.name, href: base }, { label: 'Members' }]} />;
  if (cursor !== undefined && !CURSOR_PATTERN.test(cursor)) {
    return (
      <>
        {header}
        <PageProblemView headingLevel={2} problem={{ kind: 'invalid-cursor' }} requestId="" retryHref={path} firstPageHref={`${path}?limit=${MEMBER_PAGE_LIMIT}`} />
      </>
    );
  }
  const [user, loaded] = await Promise.all([
    getCurrentUser(),
    load((call) => listMembers(call, organization.id, { limit: MEMBER_PAGE_LIMIT, cursor })),
  ]);
  if (loaded.kind === 'problem') {
    return (
      <>
        {header}
        <PageProblemView
          headingLevel={2}
          problem={loaded.problem}
          requestId={loaded.requestId}
          retryHref={path}
          firstPageHref={`${path}?limit=${MEMBER_PAGE_LIMIT}`}
          organizationName={organization.name}
          back={{ href: base, label: 'the overview' }}
        />
      </>
    );
  }
  const rows = loaded.value.members.map((member) => toRow(member, organization, user.id));
  const count = rows.length;
  return (
    <>
      {header}
      <MemberTable
        organizationName={organization.name}
        rows={rows}
        changeRole={changeMemberRoleAction}
        remove={removeMemberAction}
        leave={leaveOrganizationAction}
      />
      <KeysetPager
        label="Pagination"
        path={path}
        limit={MEMBER_PAGE_LIMIT}
        cursor={cursor}
        nextCursor={loaded.value.nextCursor}
        summary={`Showing ${count} ${count === 1 ? 'member' : 'members'}`}
      />
    </>
  );
}
