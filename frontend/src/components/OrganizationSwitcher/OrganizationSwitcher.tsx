'use client';

import { Check, ChevronsUpDown, Plus } from 'lucide-react';
import Link from '#components/Link/Link.tsx';

import styles from './OrganizationSwitcher.module.css';
import { useDisclosure } from './useDisclosure.ts';

export interface SwitcherOrganization {
  readonly id: string;
  readonly name: string;
  readonly roleLabel: string;
}

export interface OrganizationSwitcherProps {
  /** The organization of the path; null on pages without one. */
  readonly current: SwitcherOrganization | null;
  /** The memberships of `GET /v1/console/me` (at most 100). */
  readonly memberships: readonly SwitcherOrganization[];
}

/**
 * The organization switcher of docs/design/dashboard.md section D.3: links, not an ARIA menu. The
 * selected organization is the path segment of the link, never a cookie or browser storage
 * (FRONTEND_PLAN F.4 H.1).
 */
export function OrganizationSwitcher({ current, memberships }: OrganizationSwitcherProps) {
  const ref = useDisclosure();
  return (
    <details ref={ref} className={styles['disclosure']}>
      <summary className={styles['summary']}>
        <span className={styles['summaryText']}>
          <span className={styles['name']}>{current?.name ?? 'Choose an organization'}</span>
          {current === null ? null : <span className={styles['secondary']}>{current.roleLabel}</span>}
        </span>
        <ChevronsUpDown className={styles['icon']} />
        <span className="visuallyHidden">, switch organization</span>
      </summary>
      <ul className={styles['list']}>
        {memberships.map((organization) => {
          const selected = organization.id === current?.id;
          return (
            <li key={organization.id}>
              <Link href={`/organizations/${organization.id}`} aria-current={selected ? 'true' : undefined}>
                {selected ? <Check className={styles['icon']} /> : <span className={styles['spacer']} />}
                <span>
                  {organization.name}
                  <span className={styles['secondary']}> · {organization.roleLabel}</span>
                </span>
              </Link>
            </li>
          );
        })}
        {memberships.length === 0 ? null : <li className={styles['divider']} aria-hidden="true" />}
        <li>
          <Link href="/organizations">
            <span className={styles['spacer']} />
            All organizations
          </Link>
        </li>
        <li>
          <Link href="/onboarding">
            <Plus className={styles['icon']} />
            Create organization
          </Link>
        </li>
      </ul>
    </details>
  );
}
