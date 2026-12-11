import type { ReactNode } from 'react';

import { Sidebar } from '#components/Sidebar/Sidebar.tsx';
import { SiteFooter } from '#components/SiteFooter/SiteFooter.tsx';
import type { SidebarProps } from '#components/Sidebar/Sidebar.tsx';

import styles from './AppShell.module.css';
import { PendingContentFocus } from './PendingContentFocus.tsx';

/**
 * The authenticated frame of every dashboard page (docs/design/dashboard.md D.1): the skip link
 * first, the banner landmark with the sidebar (or the narrow screens' top bar), then `<main>`,
 * which the skip link targets. A Tab from `<main>` while its page is still behind the loading
 * skeleton waits for the page and reaches its first control (`PendingContentFocus`, design D.1).
 * Server Component; the sidebar and that focus binding are the client parts.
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
        <PendingContentFocus />
      </div>
    </>
  );
}
