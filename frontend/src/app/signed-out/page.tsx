import type { Metadata } from 'next';

import { button } from '#components/Button/Button.tsx';
import { PublicShell } from '#components/PublicShell/PublicShell.tsx';
import { DELETION_UNCONFIRMED_STATE } from '#lib/offboarding-form-state.ts';
import { single } from '#lib/paging.ts';
import type { Query } from '#lib/paging.ts';
import { brand } from '#lib/brand.ts';

export const metadata: Metadata = {
  title: 'Signed out',
};

/**
 * The registered post-logout redirect URI of the realm (`<dashboard origin>/signed-out`); public
 * (design E.21). Keycloak returns the end-session request's `state`: after an account deletion whose
 * answer did not arrive in time (`deletion-unconfirmed`), the page says the deletion may still be
 * completing. The value is compared, never shown.
 */
export default async function SignedOutPage({ searchParams }: { readonly searchParams: Promise<Query> }) {
  const unconfirmed = single(await searchParams, 'state') === DELETION_UNCONFIRMED_STATE;
  return (
    <PublicShell>
      <h1>You are signed out</h1>
      <p>Your {brand.productName} session has ended.</p>
      {unconfirmed ? (
        <p>
          Your account deletion may still be completing. If your account still exists, you can sign in again and delete it from
          your account page.
        </p>
      ) : null}
      <p>
        <a href="/auth/login" className={button.primary}>
          Sign in again
        </a>
      </p>
    </PublicShell>
  );
}
