import Link from '#components/Link/Link.tsx';
import { DataTable } from '#components/DataTable/DataTable.tsx';
import { RelativeTime } from '#components/RelativeTime/RelativeTime.tsx';
import { StatusBadge } from '#components/StatusBadge/StatusBadge.tsx';
import { environmentLabel } from '#lib/labels.ts';

import styles from './ProjectTable.module.css';

export interface ProjectRow {
  readonly id: string;
  readonly name: string;
  readonly environment: string;
  readonly createdAt: string;
}

/**
 * The projects panel of the organization overview (docs/design/dashboard.md E.1): each project's
 * name, a link built from its validated UUID, its environment and when it was created.
 */
export function ProjectTable({ rows }: { readonly rows: readonly ProjectRow[] }) {
  return (
    <DataTable id="projects-caption" caption="Projects" captionHidden columns={['Name', 'Environment', 'Created']} className={styles['table']}>
      {rows.map((row) => (
        <tr key={row.id}>
          <th scope="row">
            <Link href={`/projects/${row.id}`}>{row.name}</Link>
          </th>
          <td>
            <StatusBadge status={environmentLabel(row.environment)} />
          </td>
          <td>
            <RelativeTime dateTime={row.createdAt} />
          </td>
        </tr>
      ))}
    </DataTable>
  );
}
