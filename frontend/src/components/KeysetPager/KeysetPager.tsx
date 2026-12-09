import { ChevronLeft, ChevronRight } from 'lucide-react';
import Link from '#components/Link/Link.tsx';

import styles from './KeysetPager.module.css';

export interface KeysetPagerProps {
  /** The list page's path, without a query. */
  readonly path: string;
  readonly limit: number;
  /** The cursor of the page shown; "First page" appears only when there is one. */
  readonly cursor: string | undefined;
  /** The list's `nextCursor`, passed on unchanged; null on the last page. */
  readonly nextCursor: string | null;
  /** "Showing 4 members": the count of this page (keyset lists have no totals). */
  readonly summary: string;
  readonly label: string;
  /** The list's filters (`includeRevoked=true`), carried by both links: a cursor is bound to them. */
  readonly filters?: Readonly<Record<string, string>>;
}

function pageHref(path: string, limit: number, filters: Readonly<Record<string, string>>, cursor?: string): string {
  const query = new URLSearchParams({ limit: String(limit), ...filters });
  if (cursor !== undefined) {
    query.set('cursor', cursor);
  }
  return `${path}?${query.toString()}`;
}

/**
 * Keyset paging (section D.6, decision Q-D5): "Next page" carries the opaque `nextCursor`
 * unchanged and an explicit `limit`; "First page" when a cursor is shown. There is no "Previous
 * page": every page is its own URL, so the browser's Back returns to the previous one.
 */
export function KeysetPager({ path, limit, cursor, nextCursor, summary, label, filters = {} }: KeysetPagerProps) {
  return (
    <nav aria-label={label} className={styles['pager']}>
      <span className={styles['count']}>{summary}</span>
      <span className={styles['links']}>
        {cursor === undefined ? null : (
          <Link href={pageHref(path, limit, filters)}>
            <ChevronLeft className={styles['icon']} />
            First page
          </Link>
        )}
        {nextCursor === null ? null : (
          <Link href={pageHref(path, limit, filters, nextCursor)}>
            Next page
            <ChevronRight className={styles['icon']} />
          </Link>
        )}
      </span>
    </nav>
  );
}
