import type { Metadata, Viewport } from 'next';
import { headers } from 'next/headers';
import type { ReactNode } from 'react';

import '../styles/tokens.css';
import '../styles/globals.css';
import { inter } from '../styles/fonts.ts';

export const metadata: Metadata = {
  title: { default: 'HookRelay', template: '%s · HookRelay' },
  description: 'HookRelay dashboard',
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
 * script) reads the `x-nonce` request header. The design tokens, the element defaults and the Inter
 * font (docs/design/dashboard.md sections C and H) are bundled CSS from the dashboard's origin.
 */
export default async function RootLayout({ children }: Readonly<{ children: ReactNode }>) {
  await headers();
  return (
    <html lang="en" className={inter.variable}>
      <body>{children}</body>
    </html>
  );
}
