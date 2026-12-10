import { ExternalLink } from 'lucide-react';
import type { Metadata } from 'next';
import type { ReactNode } from 'react';

import { AppShell } from '#components/AppShell/AppShell.tsx';
import { DeleteAccountForm } from '#components/DeleteAccountForm/DeleteAccountForm.tsx';
import { NoValue } from '#components/NoValue/NoValue.tsx';
import { PageHeader } from '#components/PageHeader/PageHeader.tsx';
import { PublicShell } from '#components/PublicShell/PublicShell.tsx';
import { getBff } from '#server/bff.ts';
import { getCurrentUser } from '#server/dal/session.ts';
import { accountLabel, shellProps } from '#server/shell.ts';

import { deleteAccountAction } from './actions.ts';
import styles from './account.module.css';

export const metadata: Metadata = { title: 'Account' };

/**
 * `/account` (docs/FRONTEND_PLAN.md section 6 and F.7 H, design E.20): the profile from
 * `GET /v1/console/me`, the link to Keycloak's account console for the password, two-factor
 * authentication and sessions (the configured `HOOKRELAY_KEYCLOAK_ACCOUNT_URL`, never a value from
 * the request), and account deletion. The page is exempt from the `/verify-email` redirect
 * (decision Q-D4): an unverified user sees it without the organization navigation, with the
 * profile and account deletion only.
 */
export default async function AccountPage() {
  const user = await getCurrentUser();
  const accountConsole = getBff().config.keycloakAccountUrl;
  const content: ReactNode = (
    <>
      <PageHeader title="Account" />
      <section aria-labelledby="account-profile" className={styles['profile']}>
        <h2 id="account-profile">Profile</h2>
        <dl className={styles['facts']}>
          <div>
            <dt>Name</dt>
            <dd>{user.displayName ?? <NoValue text="No name" />}</dd>
          </div>
          <div>
            <dt>Email</dt>
            <dd>
              {user.email ?? <NoValue text="No email address" />}
              {user.email === null ? null : <span className={styles['secondary']}> ({user.emailVerified ? 'verified' : 'not verified'})</span>}
            </dd>
          </div>
        </dl>
        <p className={styles['console']}>
          <a href={accountConsole} aria-describedby="account-console-hint">
            Manage your password, two-factor authentication and sessions
            <ExternalLink className={styles['icon']} />
          </a>
          <span id="account-console-hint" className={styles['secondary']}>
            Opens your HookRelay sign-in account.
          </span>
        </p>
      </section>
      <DeleteAccountForm action={deleteAccountAction} />
    </>
  );
  if (!user.emailVerified) {
    return <PublicShell accountLabel={accountLabel(user)}>{content}</PublicShell>;
  }
  return <AppShell {...shellProps(user, null)}>{content}</AppShell>;
}
