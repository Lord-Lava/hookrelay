import type { Metadata } from 'next';

export const metadata: Metadata = {
  title: 'Signed out · HookRelay',
};

/** The registered post-logout redirect URI of the realm (`<dashboard origin>/signed-out`); public. */
export default function SignedOutPage() {
  return (
    <main>
      <h1>You are signed out</h1>
      <p>Your HookRelay session has ended.</p>
      <p>
        <a href="/auth/login">Sign in again</a>
      </p>
    </main>
  );
}
