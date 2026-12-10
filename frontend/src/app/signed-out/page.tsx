import type { Metadata } from 'next';

import { button } from '#components/Button/Button.tsx';
import { PublicShell } from '#components/PublicShell/PublicShell.tsx';

export const metadata: Metadata = {
  title: 'Signed out',
};

/** The registered post-logout redirect URI of the realm (`<dashboard origin>/signed-out`); public (design E.21). */
export default function SignedOutPage() {
  return (
    <PublicShell>
      <h1>You are signed out</h1>
      <p>Your HookRelay session has ended.</p>
      <p>
        <a href="/auth/login" className={button.primary}>
          Sign in again
        </a>
      </p>
    </PublicShell>
  );
}
