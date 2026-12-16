import type { Metadata, Viewport } from 'next';
import { cookies, headers } from 'next/headers';
import type { ReactNode } from 'react';

import '../styles/tokens.generated.css';
import '../styles/tokens.css';
import '../styles/fonts.css';
import '../styles/globals.css';
import { parseTheme } from '#lib/theme.ts';
import { normaliseRequestId } from '#server/log.ts';
import { REQUEST_ID_HEADER } from '#server/security/forwarded.ts';
import { THEME_COOKIE } from '#server/session/cookies.ts';
import { brand } from '#lib/brand.ts';


export const metadata: Metadata = {
  title: { default: brand.productName, template: `%s · ${brand.productName}` },
  description: `${brand.productName} dashboard`,
};

export const viewport: Viewport = {
  width: 'device-width',
  initialScale: 1,
};

/**
 * Awaiting the request headers makes every route render per request (docs/FRONTEND_PLAN.md F.2
 * H.8), public pages included: a page rendered at build time could not carry the nonce of its own
 * response's CSP. Next.js reads the nonce from the request's Content-Security-Policy header that
 * proxy.ts sets and puts it on its scripts; a component that needs it explicitly (F.8's checkout
 * script) reads the `x-nonce` request header. The design tokens (the brand registry's colours and
 * font stacks, then the dashboard's own), the typefaces and the element defaults
 * (docs/design/dashboard.md sections C and H) are bundled CSS from the dashboard's origin.
 * `data-request-id` carries the document's request ID (the proxy's `x-request-id`) to error.tsx,
 * which shows it (design D.19). `data-theme` is the visitor's theme from the `__Host-hr_theme`
 * cookie, allowlisted, dark when it is missing or invalid (decisions #70 and #71): the token
 * stylesheets select the colours from it, so the server's HTML is painted in the chosen theme at
 * once, with no script and no change to the CSP.
 */
export default async function RootLayout({ children }: Readonly<{ children: ReactNode }>) {
  const requestId = normaliseRequestId((await headers()).get(REQUEST_ID_HEADER));
  const theme = parseTheme((await cookies()).get(THEME_COOKIE)?.value);
  return (
    <html lang="en" data-theme={theme}>
      <body data-request-id={requestId}>{children}</body>
    </html>
  );
}
