'use client';

import { LayoutDashboard, MailPlus, Menu, Settings, Users, X } from 'lucide-react';
import Link from '#components/Link/Link.tsx';
import { usePathname } from 'next/navigation';
import { useRef } from 'react';

import { AccountMenu } from '#components/AccountMenu/AccountMenu.tsx';
import { OrganizationSwitcher } from '#components/OrganizationSwitcher/OrganizationSwitcher.tsx';
import type { SwitcherOrganization } from '#components/OrganizationSwitcher/OrganizationSwitcher.tsx';

import styles from './Sidebar.module.css';

const ICONS = {
  overview: LayoutDashboard,
  members: Users,
  invitations: MailPlus,
  settings: Settings,
} as const;

export interface NavItem {
  readonly href: string;
  readonly label: string;
  readonly icon: keyof typeof ICONS;
  /** Current only on exactly this path (the overview), else on the path and below it. */
  readonly exact?: boolean;
}

export interface SidebarProps {
  readonly organization: SwitcherOrganization | null;
  readonly memberships: readonly SwitcherOrganization[];
  /** The sections the role may open; items it cannot open are not rendered (section D.2). */
  readonly items: readonly NavItem[];
  readonly accountLabel: string;
}

function isCurrent(pathname: string, item: NavItem): boolean {
  return item.exact === true ? pathname === item.href : pathname === item.href || pathname.startsWith(`${item.href}/`);
}

function SidebarContent({ organization, memberships, items, accountLabel, onNavigate }: SidebarProps & { readonly onNavigate?: () => void }) {
  const pathname = usePathname();
  return (
    <div className={styles['content']}>
      <Link href="/organizations" className={styles['wordmark']} onClick={() => onNavigate?.()}>
        HookRelay
      </Link>
      <OrganizationSwitcher current={organization} memberships={memberships} />
      {items.length === 0 ? (
        <div className={styles['nav']} />
      ) : (
        <nav aria-label="Main" className={styles['nav']}>
          <ul>
            {items.map((item) => {
              const Icon = ICONS[item.icon];
              return (
                <li key={item.href}>
                  <Link
                    href={item.href}
                    className={styles['item']}
                    aria-current={isCurrent(pathname, item) ? 'page' : undefined}
                    onClick={() => onNavigate?.()}
                  >
                    <Icon className={styles['icon']} />
                    {item.label}
                  </Link>
                </li>
              );
            })}
          </ul>
        </nav>
      )}
      <div className={styles['account']}>
        <AccountMenu label={accountLabel} />
      </div>
    </div>
  );
}

/**
 * The left sidebar of decision D-UI1 inside the page's banner landmark: wordmark, organization
 * switcher, the sections, the account menu at the bottom. Below 48em it sits behind a menu button
 * in a native modal `<dialog>`: the rest of the page is inert, Escape, the close button, a backdrop
 * click and following a link close it, and focus returns to the menu button.
 */
export function Sidebar(props: SidebarProps) {
  const drawer = useRef<HTMLDialogElement>(null);
  const opener = useRef<HTMLButtonElement>(null);
  const close = (): void => drawer.current?.close();
  return (
    <header className={styles['header']}>
      <div className={styles['topBar']}>
        <button
          type="button"
          ref={opener}
          className={styles['iconButton']}
          aria-label="Open navigation"
          onClick={() => drawer.current?.showModal()}
        >
          <Menu className={styles['icon']} />
        </button>
        <Link href="/organizations" className={styles['wordmark']}>
          HookRelay
        </Link>
      </div>
      <div className={styles['static']}>
        <SidebarContent {...props} />
      </div>
      <dialog
        ref={drawer}
        className={styles['drawer']}
        aria-label="Navigation"
        onClose={() => opener.current?.focus()}
        onClick={(event) => {
          if (event.target === event.currentTarget) {
            close();
          }
        }}
      >
        <div className={styles['drawerHeader']}>
          <button type="button" className={styles['iconButton']} aria-label="Close navigation" onClick={close}>
            <X className={styles['icon']} />
          </button>
        </div>
        <SidebarContent {...props} onNavigate={close} />
      </dialog>
    </header>
  );
}
