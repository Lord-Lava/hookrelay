import type { ReactNode } from 'react';

import styles from './DataTable.module.css';

export interface DataTableProps {
  /** The caption's ID, which labels the scroll region. */
  readonly id: string;
  readonly caption: string;
  /** Hidden when the page's `h1` already names the list. */
  readonly captionHidden?: boolean;
  readonly columns: readonly string[];
  /** Column header cells that are visually hidden (an "Actions" column). */
  readonly hiddenColumns?: readonly string[];
  /** The table's minimum width, so columns scroll instead of crushing (CSS class of the caller). */
  readonly className?: string | undefined;
  readonly children: ReactNode;
}

/**
 * A data table inside a focusable, labelled region that scrolls sideways at narrow widths (the
 * region is focusable only so keyboard users can scroll it). Rows are the caller's; the identifying
 * cell of each row is a `<th scope="row">`.
 */
export function DataTable({ id, caption, captionHidden = false, columns, hiddenColumns = [], className, children }: DataTableProps) {
  return (
    <div className={styles['region']} role="region" aria-labelledby={id} tabIndex={0}>
      <table className={`${styles['table'] ?? ''} ${className ?? ''}`}>
        <caption id={id} className={captionHidden ? 'visuallyHidden' : styles['caption']}>
          {caption}
        </caption>
        <thead>
          <tr>
            {columns.map((column) => (
              <th key={column} scope="col">
                {hiddenColumns.includes(column) ? <span className="visuallyHidden">{column}</span> : column}
              </th>
            ))}
          </tr>
        </thead>
        <tbody>{children}</tbody>
      </table>
    </div>
  );
}

/** The secondary line of a cell (an email under a name). */
export function CellSecondary({ children }: { readonly children: ReactNode }) {
  return <span className={styles['secondary']}>{children}</span>;
}
