'use client';

import { ChevronUp, CircleUser, LogOut } from 'lucide-react';

import Link from '#components/Link/Link.tsx';

import styles from '#components/OrganizationSwitcher/OrganizationSwitcher.module.css';
import { useDisclosure } from '#components/OrganizationSwitcher/useDisclosure.ts';

export interface AccountMenuProps {
  /** `ConsoleMe.email`, else `displayName`, else "Your account" (section D.4). */
  readonly label: string;
  /** Opens upwards at the bottom of the sidebar; downwards in the top bar of public pages. */
  readonly direction?: 'up' | 'down';
}

/**
 * The account menu of docs/design/dashboard.md section D.4. "Sign out" is a plain HTML form posting
 * to `/auth/logout`, so it works before hydration and without JavaScript (the `<details>`
 * disclosure opens natively). "Account" opens the account page (step F.7).
 */
export function AccountMenu({ label, direction = 'up' }: AccountMenuProps) {
  const ref = useDisclosure();
  return (
    <details ref={ref} className={`${styles['disclosure'] ?? ''} ${direction === 'up' ? (styles['up'] ?? '') : ''}`} data-account-menu="">
      <summary className={styles['summary']}>
        <CircleUser className={styles['icon']} />
        <span className={styles['summaryText']}>
          <span className={styles['name']}>{label}</span>
        </span>
        <ChevronUp className={styles['icon']} />
        <span className="visuallyHidden">, account menu</span>
      </summary>
      <ul className={styles['list']}>
        <li>
          <Link href="/account">
            <CircleUser className={styles['icon']} />
            Account
          </Link>
        </li>
        <li>
          <form method="post" action="/auth/logout">
            <button type="submit">
              <LogOut className={styles['icon']} />
              Sign out
            </button>
          </form>
        </li>
      </ul>
    </details>
  );
}
