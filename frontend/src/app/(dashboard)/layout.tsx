import { redirect } from 'next/navigation';
import type { ReactNode } from 'react';

import { IdleWarning } from '#components/IdleWarning/IdleWarning.tsx';
import { emailVerificationRedirect } from '#server/dal/render.ts';
import { currentPath, getCurrentUser, peekIdleDeadline } from '#server/dal/session.ts';

import { extendSession } from './actions/extend-session.ts';
import { getIdleDeadline } from './actions/get-idle-deadline.ts';

/**
 * The session gate of every dashboard page (docs/design/dashboard.md section H.1): the proxy's
 * allowlist and `getCurrentUser()`, which verifies the session and asks the console API who the
 * user is. An unverified email goes to `/verify-email` from every dashboard path except
 * `/verify-email` and `/account` (decision Q-D4; FRONTEND_PLAN F.4 H.1). Pages render their own
 * shell: this layout cannot read the organization segment of the path. It also holds the session's
 * time-limit warning (FRONTEND_PLAN F.9 H, design D.20), which stays mounted across soft
 * navigations: its first value is the remaining time the server computes now, read without touching
 * the session, and the two Server Actions are its later checks.
 */
export default async function DashboardLayout({ children }: Readonly<{ children: ReactNode }>) {
  const user = await getCurrentUser();
  const target = emailVerificationRedirect(await currentPath(), user.emailVerified);
  if (target !== null) {
    redirect(target);
  }
  const deadline = await peekIdleDeadline();
  return (
    <>
      {children}
      <IdleWarning initial={deadline} readDeadline={getIdleDeadline} extend={extendSession} />
    </>
  );
}
