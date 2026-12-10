import type { Metadata } from 'next';
import { redirect } from 'next/navigation';

import { button } from '#components/Button/Button.tsx';
import { PublicShell } from '#components/PublicShell/PublicShell.tsx';
import { getCurrentUser } from '#server/dal/session.ts';
import { accountLabel } from '#server/shell.ts';

export const metadata: Metadata = { title: 'Verify your email address' };

/**
 * `/verify-email` (docs/FRONTEND_PLAN.md section 6, design wireframe E.2): shown while the
 * account's email is unverified. Signing in again picks up a verification made meanwhile, because
 * the new tokens carry the new `email_verified`. The "Delete account" link of E.2 points to
 * `/account`, which step F.7 adds; it is not shown before that page exists (no dead links).
 */
export default async function VerifyEmailPage() {
  const user = await getCurrentUser();
  if (user.emailVerified) {
    redirect('/organizations');
  }
  return (
    <PublicShell accountLabel={accountLabel(user)}>
      <h1>Verify your email address</h1>
      <p>
        {user.email === null
          ? 'We sent you a verification link. Open it, then sign in again to continue.'
          : `We sent a verification link to ${user.email}. Open it, then sign in again to continue.`}
      </p>
      <p>
        <a href="/auth/login?returnTo=%2Forganizations" className={button.primary}>
          Sign in again
        </a>
      </p>
      <form method="post" action="/auth/logout">
        <button type="submit" className={button.secondary}>
          Use a different account
        </button>
      </form>
      <p>Did not get the email? Sign in again and choose &ldquo;Resend&rdquo; on the sign-in page.</p>
    </PublicShell>
  );
}
