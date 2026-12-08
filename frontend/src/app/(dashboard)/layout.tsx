import type { ReactNode } from 'react';

import { getCurrentUser } from '#server/dal/session.ts';

/**
 * The authenticated shell (placeholder until step F.4): every page below it is protected by the
 * proxy's allowlist and by `getCurrentUser()`, which verifies the session and asks the console API
 * who the user is. Only the display DTO reaches the markup. Sign-out is a plain form post, so it
 * works before hydration and without JavaScript.
 */
export default async function DashboardLayout({ children }: Readonly<{ children: ReactNode }>) {
  const user = await getCurrentUser();
  return (
    <>
      <header>
        <p>HookRelay</p>
        <p>Signed in as {user.email ?? user.displayName ?? 'an account without an email address'}</p>
        <form method="post" action="/auth/logout">
          <button type="submit">Sign out</button>
        </form>
      </header>
      <main>{children}</main>
    </>
  );
}
