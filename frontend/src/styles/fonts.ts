import localFont from 'next/font/local';

/**
 * Inter, self-hosted (docs/design/dashboard.md D-UI3, Q-D2 and section H.3): the official
 * InterVariable.woff2 of Inter 4.1, unmodified, under the SIL Open Font License 1.1 (OFL.txt next to
 * it; checksums in fonts/SHA256SUMS). next/font emits the @font-face rule into the bundled CSS and
 * serves the file from /_next/static/media on the dashboard's own origin, which the CSP's
 * `font-src 'self'` and `style-src 'self'` allow; no inline style is involved. Upright only: the
 * dashboard uses no italic.
 */
export const inter = localFont({
  src: './fonts/InterVariable.woff2',
  weight: '100 900',
  style: 'normal',
  display: 'swap',
  variable: '--hr-font-inter',
  fallback: ['system-ui', 'Segoe UI', 'Roboto', 'Arial', 'sans-serif'],
});
