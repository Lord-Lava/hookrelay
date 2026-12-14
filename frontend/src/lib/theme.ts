/**
 * The dashboard's colour themes (maintainer decisions #70 and #71, 2026-12-14; docs/design/dashboard.md
 * section C): dark by default for every visitor, light, or system, which follows the device's
 * `prefers-color-scheme` in CSS only (src/styles/tokens.css). The choice lives in a cookie that only
 * the server reads; the root layout renders it as `<html data-theme>`, so the first paint already has
 * it, without any script. Pure; safe for any module.
 */

export const THEMES = ['dark', 'light', 'system'] as const;

export type Theme = (typeof THEMES)[number];

/** The theme of a visitor without a valid choice. */
export const DEFAULT_THEME: Theme = 'dark';

/** Whether `value` is exactly one of {@link THEMES} (case-sensitive; no trimming). */
export function isTheme(value: unknown): value is Theme {
  return typeof value === 'string' && (THEMES as readonly string[]).includes(value);
}

/** The allowlisted theme of a cookie or form value; a missing or any other value is the default, dark. */
export function parseTheme(value: unknown): Theme {
  return isTheme(value) ? value : DEFAULT_THEME;
}
