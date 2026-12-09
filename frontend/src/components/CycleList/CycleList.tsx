import { DataTable } from '#components/DataTable/DataTable.tsx';
import { RelativeTime } from '#components/RelativeTime/RelativeTime.tsx';
import { StatusBadge } from '#components/StatusBadge/StatusBadge.tsx';
import { cycleResultLabel } from '#lib/labels.ts';

import styles from './CycleList.module.css';

export interface CycleRow {
  readonly cycleNumber: number;
  readonly startedAt: string;
  readonly deadline: string;
  readonly maxAttempts: number;
  readonly policyVersion: string;
  readonly terminalStatus: string | null;
}

/**
 * A delivery's cycles (docs/design/dashboard.md E.17): cycle 0 is the original delivery and each
 * replay adds one; when it started, its deadline, its attempt budget and retry policy, and its
 * result ("Open" while it runs).
 */
export function CycleList({ rows }: { readonly rows: readonly CycleRow[] }) {
  const numbers = new Intl.NumberFormat('en-IN');
  return (
    <DataTable id="cycles-caption" caption="Cycles" captionHidden columns={['Cycle', 'Started', 'Deadline', 'Budget', 'Policy', 'Result']} className={styles['table']}>
      {rows.map((row) => (
        <tr key={row.cycleNumber}>
          <th scope="row" className={styles['number']}>
            {numbers.format(row.cycleNumber)}
          </th>
          <td>
            <RelativeTime dateTime={row.startedAt} />
          </td>
          <td>
            <RelativeTime dateTime={row.deadline} past={false} />
          </td>
          <td className={styles['number']}>{numbers.format(row.maxAttempts)}</td>
          <td className={styles['policy']}>{row.policyVersion}</td>
          <td>
            <StatusBadge status={cycleResultLabel(row.terminalStatus)} />
          </td>
        </tr>
      ))}
    </DataTable>
  );
}
