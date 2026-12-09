import { CircleCheck, Info, OctagonExclamationPoint, TriangleExclamationPoint } from 'lucide-react';
import type { ReactNode, Ref } from 'react';

import styles from './Banner.module.css';

export type BannerTone = 'info' | 'success' | 'warning' | 'danger';

const ICONS = {
  info: Info,
  success: CircleCheck,
  warning: TriangleExclamationPoint,
  danger: OctagonExclamationPoint,
} as const;

export interface BannerProps {
  readonly tone: BannerTone;
  readonly title?: ReactNode;
  readonly children?: ReactNode;
  /**
   * `status` (success, info) or `alert` (failures) only for a banner that appears after an action;
   * one present when the page loads has no live role (section D.15).
   */
  readonly role?: 'status' | 'alert';
  readonly id?: string;
  /** Set when the banner receives focus after a failed submission (the error summary). */
  readonly focusable?: boolean;
  readonly ref?: Ref<HTMLDivElement>;
}

/** A banner of docs/design/dashboard.md section D.15; the icon is decorative, the text carries the meaning. */
export function Banner({ tone, title, children, role, id, focusable = false, ref }: BannerProps) {
  const Icon = ICONS[tone];
  return (
    <div
      className={`${styles['banner'] ?? ''} ${styles[tone] ?? ''}`}
      role={role}
      id={id}
      ref={ref}
      tabIndex={focusable ? -1 : undefined}
    >
      <Icon className={styles['icon']} />
      <div className={styles['body']}>
        {title === undefined ? null : <p className={styles['title']}>{title}</p>}
        {children}
      </div>
    </div>
  );
}
