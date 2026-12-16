import Link from '#components/Link/Link.tsx';
import type { ReactNode } from 'react';

import { AccountMenu } from '#components/AccountMenu/AccountMenu.tsx';
import { SiteFooter } from '#components/SiteFooter/SiteFooter.tsx';
import { brand } from '#lib/brand.ts';

import styles from './PublicShell.module.css';

export interface PublicShellProps {
  /** The account menu's label when signed in; no menu otherwise. */
  readonly accountLabel?: string | undefined;
  readonly children: ReactNode;
}

/** Public and context-free pages: the text wordmark, an optional account menu, one column. */
export function PublicShell({ accountLabel, children }: PublicShellProps) {
  return (
    <>
      <a href="#main" className="skipLink">
        Skip to main content
      </a>
      <header className={styles['header']}>
        <Link href="/organizations" className={styles['wordmark']}>
          {brand.wordmark}
        </Link>
        {accountLabel === undefined ? null : (
          <div className={styles['account']}>
            <AccountMenu label={accountLabel} direction="down" />
          </div>
        )}
      </header>
      <main id="main" tabIndex={-1} className={styles['main']}>
        {children}
        <SiteFooter />
      </main>
    </>
  );
}
