import { CopyButton } from '#components/CopyButton/CopyButton.tsx';
import { DataTable, CellSecondary } from '#components/DataTable/DataTable.tsx';
import { ErrorCode } from '#components/ErrorCode/ErrorCode.tsx';
import Link from '#components/Link/Link.tsx';
import { RelativeTime } from '#components/RelativeTime/RelativeTime.tsx';
import { StatusBadge } from '#components/StatusBadge/StatusBadge.tsx';
import { TruncatedText } from '#components/TruncatedText/TruncatedText.tsx';
import { deliveryStatusLabel } from '#lib/labels.ts';

import styles from './DeliveryTable.module.css';

export interface DeliveryRow {
  readonly id: string;
  readonly status: string;
  readonly destinationUrl: string;
  readonly attemptCount: number;
  readonly lastErrorCode: string | null;
  readonly nextAttemptAt: string | null;
  /** When it became delivered, dead-lettered or cancelled ("When" of the dead letters). */
  readonly terminalAt: string | null;
  readonly createdAt: string;
}

export type DeliveryColumns = 'list' | 'event' | 'dead-letters';

export interface DeliveryTableProps {
  readonly projectId: string;
  readonly rows: readonly DeliveryRow[];
  /** `list` (E.16), `event` (the deliveries of an event, E.18) or `dead-letters` (the overview's panel, E.10). */
  readonly columns?: DeliveryColumns;
  readonly caption: string;
  readonly captionId: string;
  readonly captionHidden?: boolean;
}

const COLUMNS: Readonly<Record<DeliveryColumns, readonly string[]>> = {
  list: ['Delivery', 'Status', 'Destination', 'Attempts', 'Created'],
  event: ['Delivery', 'Status', 'Destination', 'Created'],
  'dead-letters': ['Delivery', 'Destination', 'Last error', 'When'],
};

/**
 * Deliveries (docs/design/dashboard.md E.16, E.18 and E.10): the first eight characters of the ID
 * link to the delivery's page (built from its validated UUID; the cell names the full ID for
 * assistive technology) with "Copy delivery ID", the status with the last error code or the next
 * attempt, the destination URL as text (never a link, cut with an ellipsis, design F.4), the
 * attempts and when it was created.
 */
export function DeliveryTable({ projectId, rows, columns = 'list', caption, captionId, captionHidden = true }: DeliveryTableProps) {
  const counts = new Intl.NumberFormat('en-IN');
  return (
    <DataTable id={captionId} caption={caption} captionHidden={captionHidden} columns={COLUMNS[columns]} className={styles[columns]}>
      {rows.map((row) => (
        <tr key={row.id}>
          <th scope="row">
            <span className={styles['idCell']}>
              <Link href={`/projects/${projectId}/deliveries/${row.id}`} className={styles['id']}>
                {row.id.slice(0, 8)}…<span className="visuallyHidden"> delivery {row.id}</span>
              </Link>
              <CopyButton value={row.id} label="Copy delivery ID" />
            </span>
          </th>
          {columns === 'dead-letters' ? null : (
            <td>
              <StatusBadge status={deliveryStatusLabel(row.status)} />
              {columns === 'list' && row.lastErrorCode !== null ? (
                <CellSecondary>
                  <ErrorCode code={row.lastErrorCode} />
                </CellSecondary>
              ) : null}
              {columns === 'list' && row.lastErrorCode === null && row.nextAttemptAt !== null ? (
                <CellSecondary>
                  Next <RelativeTime dateTime={row.nextAttemptAt} past={false} />
                </CellSecondary>
              ) : null}
            </td>
          )}
          <td className={styles['url']}>
            <TruncatedText text={row.destinationUrl} />
          </td>
          {columns === 'list' ? <td className={styles['number']}>{counts.format(row.attemptCount)}</td> : null}
          {columns === 'dead-letters' ? <td>{row.lastErrorCode === null ? 'None' : <ErrorCode code={row.lastErrorCode} />}</td> : null}
          <td>
            <RelativeTime dateTime={columns === 'dead-letters' ? (row.terminalAt ?? row.createdAt) : row.createdAt} />
          </td>
        </tr>
      ))}
    </DataTable>
  );
}
