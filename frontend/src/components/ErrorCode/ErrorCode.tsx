import { TruncatedText } from '#components/TruncatedText/TruncatedText.tsx';
import { errorCodeLegend } from '#lib/labels.ts';

import styles from './ErrorCode.module.css';

/**
 * An attempt's or a delivery's error code (docs/design/dashboard.md F.6, decision Q-D7): the code
 * as mono text, never a link, with its legend sentence ("Unrecognised code" for a code this
 * dashboard does not know). `inline` puts the sentence visibly after the code (delivery detail);
 * in lists the code is cut with an ellipsis and the code with its sentence is the cell's accessible
 * description and tooltip (design F.4 and F.6).
 */
export function ErrorCode({ code, inline = false }: { readonly code: string; readonly inline?: boolean }) {
  const legend = errorCodeLegend(code);
  if (!inline) {
    return (
      <span className={styles['listed']}>
        <TruncatedText text={legend.code} description={`${legend.code}: ${legend.meaning}`} />
      </span>
    );
  }
  return (
    <span className={styles['code']}>
      <code className={styles['mono']}>{legend.code}</code>
      <span className={styles['meaning']}>: {legend.meaning}</span>
    </span>
  );
}
