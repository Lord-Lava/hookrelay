import { DataTable } from '#components/DataTable/DataTable.tsx';
import { NoValue } from '#components/NoValue/NoValue.tsx';
import { RelativeTime } from '#components/RelativeTime/RelativeTime.tsx';
import { StatusBadge } from '#components/StatusBadge/StatusBadge.tsx';
import { TruncatedText } from '#components/TruncatedText/TruncatedText.tsx';
import { endpointStateLabel } from '#lib/labels.ts';

import styles from './EndpointTable.module.css';

export interface EndpointRow {
  readonly id: string;
  readonly url: string;
  readonly description: string | null;
  readonly enabled: boolean;
  readonly createdAt: string;
}

export interface EndpointTableProps {
  readonly projectId: string;
  readonly rows: readonly EndpointRow[];
  /** The overview's panel leaves the description out (design E.10). */
  readonly compact?: boolean;
  readonly caption?: string;
  readonly captionId?: string;
}

/**
 * The endpoints of a project (docs/design/dashboard.md E.13 and the panel of E.10). The URL is the
 * text of a link whose target is the endpoint's page, built from its validated UUID; the endpoint's
 * URL itself is never an `href` (FRONTEND_PLAN section 5.4). Long URLs are cut with an ellipsis, the
 * whole URL in the link's text, description and tooltip (design F.4).
 */
export function EndpointTable({ projectId, rows, compact = false, caption = 'Endpoints', captionId = 'endpoints-caption' }: EndpointTableProps) {
  const columns = compact ? ['URL', 'State', 'Created'] : ['URL', 'Description', 'State', 'Created'];
  return (
    <DataTable id={captionId} caption={caption} captionHidden columns={columns} className={compact ? styles['compact'] : styles['table']}>
      {rows.map((row) => (
        <tr key={row.id}>
          <th scope="row" className={styles['url']}>
            <TruncatedText text={row.url} href={`/projects/${projectId}/endpoints/${row.id}`} />
          </th>
          {compact ? null : <td className={styles['description']}>{row.description ?? <NoValue text="No description" />}</td>}
          <td>
            <StatusBadge status={endpointStateLabel(row.enabled)} />
          </td>
          <td>
            <RelativeTime dateTime={row.createdAt} />
          </td>
        </tr>
      ))}
    </DataTable>
  );
}
