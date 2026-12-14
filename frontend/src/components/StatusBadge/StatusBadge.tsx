import { Circle, CircleCheck, CircleMinus, CircleQuestionMark, Clock, Contrast, SquareX } from 'lucide-react';
import type { LucideIcon } from 'lucide-react';

import type { StatusGlyph, StatusLabel } from '#lib/labels.ts';

import styles from './StatusBadge.module.css';

/** The icon of each glyph shape (src/lib/labels.ts, design D.7); `none` draws nothing. */
const GLYPHS: Readonly<Record<Exclude<StatusGlyph, 'none'>, LucideIcon>> = {
  check: CircleCheck,
  clock: Clock,
  cross: SquareX,
  ring: Circle,
  half: Contrast,
  bar: CircleMinus,
  question: CircleQuestionMark,
};

/**
 * A status badge (docs/design/dashboard.md section D.7): always text; the tone's colour and the
 * glyph's shape repeat it, so the state is never told by colour alone. The glyph is decorative
 * (`aria-hidden`, lucide's default) and drawn in `currentColor`, the badge's text colour, which
 * also holds in forced-colours mode.
 */
export function StatusBadge({ status }: { readonly status: StatusLabel }) {
  const Glyph = status.glyph === 'none' ? null : GLYPHS[status.glyph];
  return (
    <span className={`${styles['badge'] ?? ''} ${styles[status.tone] ?? ''}`} data-status-glyph={status.glyph}>
      {Glyph === null ? null : <Glyph className={styles['glyph']} />}
      {status.label}
    </span>
  );
}
