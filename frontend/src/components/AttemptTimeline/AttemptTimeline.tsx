import { DataTable } from '#components/DataTable/DataTable.tsx';
import { ErrorCode } from '#components/ErrorCode/ErrorCode.tsx';
import { NoValue } from '#components/NoValue/NoValue.tsx';
import { RelativeTime } from '#components/RelativeTime/RelativeTime.tsx';
import { StatusBadge } from '#components/StatusBadge/StatusBadge.tsx';
import { attemptOutcomeLabel } from '#lib/labels.ts';

import styles from './AttemptTimeline.module.css';

export interface AttemptRow {
  readonly id: string;
  readonly attemptNumber: number;
  readonly cycleNumber: number;
  readonly outcome: string;
  readonly httpStatus: number | null;
  readonly errorCode: string | null;
  readonly durationMs: number | null;
  readonly startedAt: string;
}

/**
 * A delivery's attempts over all its cycles (docs/design/dashboard.md E.17), drawn as a table: the
 * attempt's number and cycle, its outcome, the receiver's HTTP status and the error code as text
 * with the legend of section F.6, the duration in milliseconds and when it started.
 */
export function AttemptTimeline({ rows }: { readonly rows: readonly AttemptRow[] }) {
  const numbers = new Intl.NumberFormat('en-IN');
  return (
    <DataTable
      id="attempts-caption"
      caption="Attempts"
      captionHidden
      columns={['Attempt', 'Cycle', 'Outcome', 'HTTP status', 'Error code', 'Duration', 'Started']}
      className={styles['table']}
    >
      {rows.map((row) => (
        <tr key={row.id}>
          <th scope="row" className={styles['number']}>
            {numbers.format(row.attemptNumber)}
          </th>
          <td className={styles['number']}>{numbers.format(row.cycleNumber)}</td>
          <td>
            <StatusBadge status={attemptOutcomeLabel(row.outcome)} />
          </td>
          <td className={styles['number']}>{row.httpStatus === null ? <NoValue text="No response" /> : String(row.httpStatus)}</td>
          <td>{row.errorCode === null ? <NoValue text="None" /> : <ErrorCode code={row.errorCode} />}</td>
          <td className={styles['number']}>{row.durationMs === null ? <NoValue text="Not finished" /> : `${numbers.format(row.durationMs)} ms`}</td>
          <td>
            <RelativeTime dateTime={row.startedAt} />
          </td>
        </tr>
      ))}
    </DataTable>
  );
}
