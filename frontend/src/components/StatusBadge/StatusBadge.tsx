import type { StatusLabel } from '#lib/labels.ts';

import styles from './StatusBadge.module.css';

/** A status badge (docs/design/dashboard.md section D.7): always text, the tone repeats it. */
export function StatusBadge({ status }: { readonly status: StatusLabel }) {
  return <span className={`${styles['badge'] ?? ''} ${styles[status.tone] ?? ''}`}>{status.label}</span>;
}
