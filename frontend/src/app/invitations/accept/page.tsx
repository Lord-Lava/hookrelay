import type { Metadata } from 'next';
import { cookies } from 'next/headers';

import { AcceptInvitation } from '#components/AcceptInvitation/AcceptInvitation.tsx';
import { PublicShell } from '#components/PublicShell/PublicShell.tsx';
import { getBff } from '#server/bff.ts';
import { getCurrentUser, peekSession } from '#server/dal/session.ts';
import { INVITE_COOKIE } from '#server/session/cookies.ts';
import { accountLabel } from '#server/shell.ts';

import { acceptInvitationAction } from './actions.ts';

export const metadata: Metadata = { title: 'Accept an invitation' };

/**
 * `/invitations/accept#token=…` (public; docs/FRONTEND_PLAN.md F.4 H.3, design E.8). The token is
 * in the fragment, which no browser sends to a server: the page's script reads it, removes it from
 * the address bar at once and posts it to `/invitations/stash`. Without a session the browser then
 * signs in and comes back here; with one, a Server Action accepts the stashed token.
 */
export default async function AcceptInvitationPage() {
  const session = await peekSession();
  const user = session === null ? null : await getCurrentUser();
  const inviteCookie = (await cookies()).get(INVITE_COOKIE)?.value;
  return (
    <PublicShell accountLabel={user === null ? undefined : accountLabel(user)}>
      <AcceptInvitation
        signedIn={user !== null}
        email={user?.email ?? null}
        stashed={getBff().invitations.has(inviteCookie)}
        stashCookie={inviteCookie !== undefined}
        accept={acceptInvitationAction}
      />
    </PublicShell>
  );
}
