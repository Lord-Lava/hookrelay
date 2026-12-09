import { redirect } from 'next/navigation';
import type { ReactNode } from 'react';

import { emailVerificationRedirect } from '#server/dal/render.ts';
import { currentPath, getCurrentUser } from '#server/dal/session.ts';

/**
 * The session gate of every dashboard page (docs/design/dashboard.md section H.1): the proxy's
 * allowlist and `getCurrentUser()`, which verifies the session and asks the console API who the
 * user is. An unverified email goes to `/verify-email` from every dashboard path except
 * `/verify-email` and `/account` (decision Q-D4; FRONTEND_PLAN F.4 H.1). Pages render their own
 * shell: this layout cannot read the organization segment of the path.
 */
export default async function DashboardLayout({ children }: Readonly<{ children: ReactNode }>) {
  const user = await getCurrentUser();
  const target = emailVerificationRedirect(await currentPath(), user.emailVerified);
  if (target !== null) {
    redirect(target);
  }
  return children;
}
