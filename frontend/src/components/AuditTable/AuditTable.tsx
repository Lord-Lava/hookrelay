import { CopyButton } from '#components/CopyButton/CopyButton.tsx';
import { CellSecondary, DataTable } from '#components/DataTable/DataTable.tsx';
import { RelativeTime } from '#components/RelativeTime/RelativeTime.tsx';
import { TruncatedText } from '#components/TruncatedText/TruncatedText.tsx';
import { auditActionLabel, auditActorLabel, auditDetailsText, auditTargetLabel } from '#lib/labels.ts';

import styles from './AuditTable.module.css';

export interface AuditRow {
  readonly id: string;
  readonly action: string;
  readonly targetType: string;
  readonly targetId: string | null;
  /** The project's name when the row belongs to a project the page knows; else its ID. */
  readonly project: { readonly id: string; readonly name: string | null } | null;
  readonly actor: { readonly type: string; readonly email: string | null };
  readonly details: readonly (readonly [name: string, value: string])[];
  readonly requestId: string | null;
  readonly createdAt: string;
}

export interface AuditTableProps {
  readonly rows: readonly AuditRow[];
}

/** The first eight characters and an ellipsis (design F.4, "Identifiers"); short values whole. */
function prefix(value: string): string {
  return value.length > 9 ? `${value.slice(0, 8)}…` : value;
}

/**
 * The audit log (docs/FRONTEND_PLAN.md F.7 H, design E.19), newest first: when (relative, the
 * exact local time and UTC on hover and focus), the actor (an email, "Deleted user", the product name or
 * "Operator") with the row's project, the action's label with the API's allowlisted details as
 * "key value" text and the request ID, and the target's kind with the first eight characters of
 * its ID and a copy button. Long values are cut with an ellipsis, the whole value being the
 * accessible description and the focus tooltip. Every value is text; nothing is a link.
 */
export function AuditTable({ rows }: AuditTableProps) {
  return (
    <DataTable id="audit-caption" caption="Changes, newest first" captionHidden columns={['When', 'Actor', 'Action', 'Target']} className={styles['table']}>
      {rows.map((row) => {
        const action = auditActionLabel(row.action);
        const details = auditDetailsText(row.details);
        const target = auditTargetLabel(row.targetType);
        return (
          <tr key={row.id}>
            <th scope="row" className={styles['when']}>
              <RelativeTime dateTime={row.createdAt} />
            </th>
            <td className={styles['actor']}>
              <TruncatedText text={auditActorLabel(row.actor)} mono={false} />
              {row.project === null ? null : (
                <CellSecondary>
                  <TruncatedText text={row.project.name ?? `Project ${prefix(row.project.id)}`} description={row.project.name ?? `Project ${row.project.id}`} mono={row.project.name === null} />
                </CellSecondary>
              )}
            </td>
            <td className={styles['action']}>
              {action.recognised ? <span>{action.label}</span> : <TruncatedText text={action.label} />}
              {details === '' ? null : (
                <CellSecondary>
                  <TruncatedText text={details} mono={false} />
                </CellSecondary>
              )}
              {row.requestId === null ? null : (
                <CellSecondary>
                  <span className={styles['request']}>
                    Request ID <span className={styles['mono']}>{prefix(row.requestId)}</span>
                    <CopyButton value={row.requestId} label="Copy request ID" />
                  </span>
                </CellSecondary>
              )}
            </td>
            <td className={styles['target']}>
              <span className={styles['request']}>
                <span>
                  {target}
                  {row.targetId === null || row.targetType === 'ORGANIZATION' ? null : (
                    <>
                      {' '}
                      <span className={styles['mono']}>{prefix(row.targetId)}</span>
                      <span className="visuallyHidden"> {row.targetId}</span>
                    </>
                  )}
                </span>
                {row.targetId === null || row.targetType === 'ORGANIZATION' ? null : (
                  <CopyButton value={row.targetId} label={`Copy ${target.toLowerCase()} ID`} />
                )}
              </span>
            </td>
          </tr>
        );
      })}
    </DataTable>
  );
}
