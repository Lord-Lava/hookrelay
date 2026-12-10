import { ChevronLeft, ChevronRight } from 'lucide-react';

import Link from '#components/Link/Link.tsx';
import { pageCount } from '#lib/paging.ts';

import styles from './OffsetPager.module.css';

export interface OffsetPagerProps {
  /** The list page's path, without a query. */
  readonly path: string;
  /** The page shown, 0-based. */
  readonly page: number;
  readonly size: number;
  readonly total: number;
  /** "25 endpoints": the list's total with its noun. */
  readonly summary: string;
  readonly label: string;
  /** The query parameters' names, when the list is not the page's only one. */
  readonly pageParam?: string;
  readonly sizeParam?: string;
  /** A section of the page the links return to (`#subscriptions`). */
  readonly fragment?: string;
}

/** A page's link with `page` and `size` always explicit. */
export function offsetHref(path: string, page: number, size: number, pageParam = 'page', sizeParam = 'size', fragment = ''): string {
  return `${path}?${new URLSearchParams({ [pageParam]: String(page), [sizeParam]: String(size) }).toString()}${fragment}`;
}

/**
 * Offset paging (docs/design/dashboard.md D.6; FRONTEND_PLAN F.6 H.1): "Page N of M" from `total`,
 * "Previous page" and "Next page" as real links with explicit `page` and `size` (decision Q-D5 keeps
 * "Previous page" for offset lists), the ends as plain text (not disabled controls), and the list's
 * total. The page itself renders a link to the last page instead of a page beyond it.
 */
export function OffsetPager({ path, page, size, total, summary, label, pageParam = 'page', sizeParam = 'size', fragment = '' }: OffsetPagerProps) {
  const pages = pageCount(total, size);
  return (
    <nav aria-label={label} className={styles['pager']}>
      <span className={styles['count']}>{summary}</span>
      <span className={styles['position']}>
        Page {Math.min(page, pages - 1) + 1} of {pages}
      </span>
      <span className={styles['links']}>
        {page > 0 ? (
          <Link href={offsetHref(path, page - 1, size, pageParam, sizeParam, fragment)}>
            <ChevronLeft className={styles['icon']} />
            Previous page
          </Link>
        ) : (
          <span className={styles['end']}>Previous page</span>
        )}
        {page + 1 < pages ? (
          <Link href={offsetHref(path, page + 1, size, pageParam, sizeParam, fragment)}>
            Next page
            <ChevronRight className={styles['icon']} />
          </Link>
        ) : (
          <span className={styles['end']}>Next page</span>
        )}
      </span>
    </nav>
  );
}
