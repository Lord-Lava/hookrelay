import { cookies } from 'next/headers';
import type { ReactNode } from 'react';

import { AppShell } from '#components/AppShell/AppShell.tsx';
import { PublicShell } from '#components/PublicShell/PublicShell.tsx';
import { ThemeChoice } from '#components/ThemeChoice/ThemeChoice.tsx';
import { parseTheme } from '#lib/theme.ts';
import { getCurrentUser } from '#server/dal/session.ts';
import { THEME_COOKIE } from '#server/session/cookies.ts';
import { accountLabel, shellProps } from '#server/shell.ts';

/**
 * The shell of `/account` (docs/design/dashboard.md D.1 and E.20): the app shell for a verified
 * user, the public shell without the organization navigation for an unverified one (decision Q-D4).
 * In a layout, so the page's loading state (D.18) is shown inside the shell's `<main>`, with the
 * header and sidebar, while the page's console calls run (F.7 UI review U4).
 *
 * The theme choice (E.20 "Appearance", decisions #71 and #103) follows the page here, outside the
 * page's loading boundary: a streamed page segment is revealed by a script, so without JavaScript
 * only what the layout renders reaches the screen, and the choice must work without it. It shows
 * the theme of the `__Host-hr_theme` cookie, the one the root layout rendered.
 */
export default async function AccountLayout({ children }: Readonly<{ children: ReactNode }>) {
  const user = await getCurrentUser();
  const content = (
    <>
      {children}
      <ThemeChoice current={parseTheme((await cookies()).get(THEME_COOKIE)?.value)} />
    </>
  );
  if (!user.emailVerified) {
    return <PublicShell accountLabel={accountLabel(user)}>{content}</PublicShell>;
  }
  return <AppShell {...shellProps(user, null)}>{content}</AppShell>;
}
