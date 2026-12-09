import styles from './Button.module.css';

/** The class names of the button variants (docs/design/dashboard.md section D.8). */
export const button = {
  primary: styles['primary'] ?? '',
  secondary: styles['secondary'] ?? '',
  danger: styles['danger'] ?? '',
  ghost: styles['ghost'] ?? '',
  ghostDanger: styles['ghostDanger'] ?? '',
  compact: styles['compact'] ?? '',
  icon: styles['icon'] ?? '',
} as const;

/** Joins class names, leaving out empty ones. */
export function classes(...names: ReadonlyArray<string | false | undefined>): string {
  return names.filter((name): name is string => typeof name === 'string' && name !== '').join(' ');
}
