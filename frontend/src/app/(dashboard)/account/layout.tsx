import type { ReactNode } from 'react';

import { AppShell } from '#components/AppShell/AppShell.tsx';
import { PublicShell } from '#components/PublicShell/PublicShell.tsx';
import { getCurrentUser } from '#server/dal/session.ts';
import { accountLabel, shellProps } from '#server/shell.ts';

/**
 * The shell of `/account` (docs/design/dashboard.md D.1 and E.20): the app shell for a verified
 * user, the public shell without the organization navigation for an unverified one (decision Q-D4).
 * In a layout, so the page's loading state (D.18) is shown inside the shell's `<main>`, with the
 * header and sidebar, while the page's console calls run (F.7 UI review U4).
 */
export default async function AccountLayout({ children }: Readonly<{ children: ReactNode }>) {
  const user = await getCurrentUser();
  if (!user.emailVerified) {
    return <PublicShell accountLabel={accountLabel(user)}>{children}</PublicShell>;
  }
  return <AppShell {...shellProps(user, null)}>{children}</AppShell>;
}
