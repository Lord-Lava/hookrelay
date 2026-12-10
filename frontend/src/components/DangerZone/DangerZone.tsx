import type { ReactNode } from 'react';

import styles from './DangerZone.module.css';

export interface DangerZoneProps {
  /** The heading's ID, which labels the section. */
  readonly id: string;
  /** The one destructive action of the panel, for example "Delete your account". */
  readonly action: string;
  readonly children: ReactNode;
}

/**
 * The danger zone of docs/design/dashboard.md E.5 and E.20 (step F.7): a section with a red border,
 * the `h3` "Danger zone", the action it holds, then the effect and the typed confirmation. A plain
 * component, used by the client forms that hold its content.
 */
export function DangerZone({ id, action, children }: DangerZoneProps) {
  return (
    <section aria-labelledby={id} className={styles['zone']}>
      <h3 id={id}>Danger zone</h3>
      <p className={styles['action']}>{action}</p>
      {children}
    </section>
  );
}
