import type { ReactNode } from 'react';

import { Sidebar } from '#components/Sidebar/Sidebar.tsx';
import { SiteFooter } from '#components/SiteFooter/SiteFooter.tsx';
import type { SidebarProps } from '#components/Sidebar/Sidebar.tsx';

import styles from './AppShell.module.css';

/**
 * The authenticated frame of every dashboard page (docs/design/dashboard.md D.1): the skip link
 * first, the banner landmark with the sidebar (or the narrow screens' top bar), then `<main>`,
 * which the skip link targets. Server Component; the sidebar is the client part.
 */
export function AppShell({ children, ...sidebar }: SidebarProps & { readonly children: ReactNode }) {
  return (
    <>
      <a href="#main" className="skipLink">
        Skip to main content
      </a>
      <div className={styles['shell']}>
        <Sidebar {...sidebar} />
        <main id="main" tabIndex={-1} className={styles['main']}>
          <div className={styles['inner']}>{children}</div>
          <SiteFooter />
        </main>
      </div>
    </>
  );
}
