import { button } from '#components/Button/Button.tsx';
import type { Theme } from '#lib/theme.ts';

import styles from './ThemeChoice.module.css';

const OPTIONS: ReadonlyArray<{ readonly value: Theme; readonly label: string }> = [
  { value: 'dark', label: 'Dark' },
  { value: 'light', label: 'Light' },
  { value: 'system', label: 'System' },
];

/**
 * The theme choice of the account page (docs/design/dashboard.md E.20, "Appearance"; maintainer
 * decision #71): a native radio group in a fieldset, so the arrow keys move between the choices
 * and assistive technology reads the group's name and hint, and a plain form post to
 * `/account/theme` that works without JavaScript. `autoComplete="off"` keeps a browser from
 * restoring an unsaved choice on reload (Firefox does), so the checked button is always the saved
 * theme. The server checks the current theme, so the page shows it before any script runs. A
 * Server Component, rendered by the account layout after the page (outside its loading boundary,
 * so it is there without JavaScript); marked as after the page's content, so a Tab from `<main>`
 * while the page loads still waits for the page (D.1).
 */
export function ThemeChoice({ current }: { readonly current: Theme }) {
  return (
    <section aria-labelledby="appearance" className={styles['section']} data-after-page-content="">
      <h2 id="appearance">Appearance</h2>
      <form method="post" action="/account/theme" autoComplete="off" className={styles['form']}>
        <fieldset className={styles['fieldset']} aria-describedby="theme-hint">
          <legend className={styles['legend']}>Theme</legend>
          <p id="theme-hint" className={styles['hint']}>
            Dark is the default. System follows the light or dark setting of your device. Saved in this browser.
          </p>
          <div className={styles['options']}>
            {OPTIONS.map((option) => (
              <label key={option.value} className={styles['option']}>
                <input type="radio" name="theme" value={option.value} defaultChecked={option.value === current} className={styles['radio']} />
                {option.label}
              </label>
            ))}
          </div>
        </fieldset>
        <button type="submit" className={button.secondary}>
          Save theme
        </button>
      </form>
    </section>
  );
}
