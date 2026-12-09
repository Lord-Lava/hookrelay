import type { Metadata } from 'next';

import { AppShell } from '#components/AppShell/AppShell.tsx';
import { OrganizationNameForm } from '#components/OrganizationNameForm/OrganizationNameForm.tsx';
import { PageHeader } from '#components/PageHeader/PageHeader.tsx';
import { getCurrentUser } from '#server/dal/session.ts';
import { shellProps } from '#server/shell.ts';

import { createOrganizationAction } from './actions.ts';

export const metadata: Metadata = { title: 'Create an organization' };

/**
 * `/onboarding` (docs/FRONTEND_PLAN.md F.4 H.1, design wireframe E.3): a first sign-in without
 * memberships lands here from `/organizations`; a member of other organizations reaches it from
 * the switcher. Creating an organization makes the user its owner.
 */
export default async function OnboardingPage() {
  const user = await getCurrentUser();
  const first = user.memberships.length === 0;
  return (
    <AppShell {...shellProps(user, null)}>
      <PageHeader title={first ? 'Create your organization' : 'Create an organization'} />
      <p>An organization holds your projects and the people who work on them. You become its owner.</p>
      <OrganizationNameForm
        action={createOrganizationAction}
        submitLabel="Create organization"
        pendingLabel="Creating…"
        hint="The name your team will recognise. You can change it later."
      />
      {first ? <p>Were you invited? Open the invitation link you received instead.</p> : null}
    </AppShell>
  );
}
