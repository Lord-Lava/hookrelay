// <theme-control>: Dark / Light / System buttons with aria-pressed (plan 5.6). The element is
// rendered hidden and only shown here, so a visitor without JavaScript never sees a dead control.
// The choice is stored under the key public/theme-init.js reads before first paint. No transition
// runs on a theme change: tokens.css declares transitions only on hover and focus states.
const KEY = 'hr-theme';
const THEMES = ['dark', 'light', 'system'] as const;
type Theme = (typeof THEMES)[number];

function isTheme(value: string | null): value is Theme {
  return value !== null && (THEMES as readonly string[]).includes(value);
}

function storedTheme(): Theme {
  try {
    const value = window.localStorage.getItem(KEY);
    return isTheme(value) ? value : 'dark';
  } catch {
    return 'dark';
  }
}

class ThemeControl extends HTMLElement {
  connectedCallback(): void {
    const buttons = [...this.querySelectorAll<HTMLButtonElement>('button[data-theme-value]')];
    // Every control on the page (the header's and the menu's) shows the same choice.
    const render = (theme: Theme): void => {
      for (const button of document.querySelectorAll<HTMLButtonElement>('theme-control button[data-theme-value]')) {
        button.setAttribute('aria-pressed', String(button.dataset.themeValue === theme));
      }
    };
    for (const button of buttons) {
      button.addEventListener('click', () => {
        const value = button.dataset.themeValue ?? null;
        if (!isTheme(value)) return;
        document.documentElement.setAttribute('data-theme', value);
        try {
          window.localStorage.setItem(KEY, value);
        } catch {
          // The choice then lasts for this page only.
        }
        render(value);
      });
    }
    render(storedTheme());
    this.hidden = false;
  }
}

if (!customElements.get('theme-control')) customElements.define('theme-control', ThemeControl);
