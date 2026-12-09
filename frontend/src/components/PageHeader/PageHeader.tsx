import { ChevronRight } from 'lucide-react';
import Link from '#components/Link/Link.tsx';
import type { ReactNode } from 'react';

import styles from './PageHeader.module.css';

export interface Crumb {
  readonly label: string;
  /** Omitted for the last crumb, the current page, and for a level without its own page ("Events"). */
  readonly href?: string;
}

export interface PageHeaderProps {
  readonly title: string;
  readonly crumbs?: readonly Crumb[];
  readonly meta?: ReactNode;
  /** At most one primary action, absent when the role lacks the permission. */
  readonly action?: ReactNode;
}

/** The page's breadcrumb, its one `h1`, a metadata line and its primary action (section D.5). */
export function PageHeader({ title, crumbs = [], meta, action }: PageHeaderProps) {
  return (
    <div className={styles['header']}>
      {crumbs.length === 0 ? null : (
        <nav aria-label="Breadcrumb" className={styles['crumbs']}>
          <ol>
            {crumbs.map((crumb, index) => (
              <li key={`${crumb.label}-${index}`}>
                {index > 0 ? <ChevronRight className={styles['separator']} /> : null}
                {crumb.href !== undefined ? <Link href={crumb.href}>{crumb.label}</Link> : index === crumbs.length - 1 ? <span aria-current="page">{crumb.label}</span> : <span>{crumb.label}</span>}
              </li>
            ))}
          </ol>
        </nav>
      )}
      <div className={styles['titleRow']}>
        <h1 className={styles['title']}>{title}</h1>
        {action}
      </div>
      {meta === undefined ? null : <div className={styles['meta']}>{meta}</div>}
    </div>
  );
}
