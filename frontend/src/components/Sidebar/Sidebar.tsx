'use client';

import { Folder, KeyRound, LayoutDashboard, MailPlus, Menu, ScrollText, Send, Settings, Users, Webhook, X } from 'lucide-react';
import Link from '#components/Link/Link.tsx';
import { usePathname } from 'next/navigation';
import { useId, useRef } from 'react';

import { AccountMenu } from '#components/AccountMenu/AccountMenu.tsx';
import { OrganizationSwitcher } from '#components/OrganizationSwitcher/OrganizationSwitcher.tsx';
import type { SwitcherOrganization } from '#components/OrganizationSwitcher/OrganizationSwitcher.tsx';
import { isCurrentItem } from '#lib/navigation.ts';
import { brand } from '#lib/brand.ts';

import styles from './Sidebar.module.css';

const ICONS = {
  overview: LayoutDashboard,
  members: Users,
  invitations: MailPlus,
  audit: ScrollText,
  settings: Settings,
  apiKeys: KeyRound,
  endpoints: Webhook,
  deliveries: Send,
} as const;

export interface NavItem {
  readonly href: string;
  readonly label: string;
  readonly icon?: keyof typeof ICONS;
  /** Current only on exactly this path (the overview), else on the path and below it. */
  readonly exact?: boolean;
  /** Other path prefixes it is current for (`#lib/navigation.ts`). */
  readonly alsoCurrentBelow?: readonly string[];
}

/** The "Projects" group: a label for a nested list with the current project's sections (section D.2). */
export interface NavGroup {
  readonly kind: 'projects';
  readonly label: string;
  readonly project: { readonly name: string; readonly environmentLabel: string; readonly items: readonly NavItem[] } | null;
  readonly allProjects: NavItem;
}

export interface SidebarProps {
  readonly organization: SwitcherOrganization | null;
  readonly memberships: readonly SwitcherOrganization[];
  /** The sections the role may open; items it cannot open are not rendered (section D.2). */
  readonly items: readonly (NavItem | NavGroup)[];
  readonly accountLabel: string;
}


function NavLink({ item, pathname, onNavigate }: { readonly item: NavItem; readonly pathname: string; readonly onNavigate?: (() => void) | undefined }) {
  const Icon = item.icon === undefined ? null : ICONS[item.icon];
  return (
    <Link href={item.href} className={styles['item']} aria-current={isCurrentItem(pathname, item) ? 'page' : undefined} onClick={() => onNavigate?.()}>
      {Icon === null ? null : <Icon className={styles['icon']} />}
      {item.label}
    </Link>
  );
}

/** The group label is plain text that labels its nested list (`aria-labelledby`), not a link. */
function NavGroupItem({ group, pathname, onNavigate }: { readonly group: NavGroup; readonly pathname: string; readonly onNavigate?: (() => void) | undefined }) {
  const groupId = useId();
  const projectId = useId();
  return (
    <li>
      <span id={groupId} className={styles['groupLabel']}>
        <Folder className={styles['icon']} />
        {group.label}
      </span>
      <ul aria-labelledby={groupId} className={styles['nested']}>
        {group.project === null ? null : (
          <li>
            <span id={projectId} className={styles['project']}>
              <span className={styles['projectName']} title={group.project.name}>
                {group.project.name}
              </span>
              <span className={styles['environment']}>{group.project.environmentLabel}</span>
            </span>
            <ul aria-labelledby={projectId} className={styles['nested']}>
              {group.project.items.map((item) => (
                <li key={item.href}>
                  <NavLink item={item} pathname={pathname} onNavigate={onNavigate} />
                </li>
              ))}
            </ul>
          </li>
        )}
        <li>
          <NavLink item={group.allProjects} pathname={pathname} onNavigate={onNavigate} />
        </li>
      </ul>
    </li>
  );
}

function SidebarContent({ organization, memberships, items, accountLabel, onNavigate }: SidebarProps & { readonly onNavigate?: () => void }) {
  const pathname = usePathname();
  return (
    <div className={styles['content']}>
      <Link href="/organizations" className={styles['wordmark']} onClick={() => onNavigate?.()}>
        {brand.wordmark}
      </Link>
      <OrganizationSwitcher current={organization} memberships={memberships} />
      {items.length === 0 ? (
        <div className={styles['nav']} />
      ) : (
        <nav aria-label="Main" className={styles['nav']}>
          <ul>
            {items.map((item) =>
              'kind' in item ? (
                <NavGroupItem key={item.kind} group={item} pathname={pathname} onNavigate={onNavigate} />
              ) : (
                <li key={item.href}>
                  <NavLink item={item} pathname={pathname} onNavigate={onNavigate} />
                </li>
              ),
            )}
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
          {brand.wordmark}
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
