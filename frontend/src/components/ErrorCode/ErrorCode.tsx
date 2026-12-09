import { errorCodeLegend } from '#lib/labels.ts';

import styles from './ErrorCode.module.css';

/**
 * An attempt's or a delivery's error code (docs/design/dashboard.md F.6, decision Q-D7): the code
 * as mono text, never a link, with its legend sentence ("Unrecognised code" for a code this
 * dashboard does not know). `inline` puts the sentence after the code (delivery detail); otherwise
 * it is visually hidden text that assistive technology reads with the code (lists).
 */
export function ErrorCode({ code, inline = false }: { readonly code: string; readonly inline?: boolean }) {
  const legend = errorCodeLegend(code);
  return (
    <span className={styles['code']}>
      <code className={styles['mono']}>{legend.code}</code>
      {inline ? <span className={styles['meaning']}>: {legend.meaning}</span> : <span className="visuallyHidden">: {legend.meaning}</span>}
    </span>
  );
}
