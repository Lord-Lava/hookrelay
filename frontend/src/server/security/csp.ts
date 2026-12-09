import 'server-only';

export interface CspOptions {
  /** Base64 of 16 random bytes, fresh for every request (proxy.ts). */
  readonly nonce: string;
  /** The sign-in host's origin: the sign-out form's redirect after submission goes there. */
  readonly authOrigin: string;
  /** The dashboard origin; `upgrade-insecure-requests` is sent only when it is HTTPS. */
  readonly dashboardOrigin: string;
  /** `NODE_ENV === 'development'` only (`next dev`). */
  readonly development: boolean;
}

/**
 * The nonce Content-Security-Policy of docs/FRONTEND_PLAN.md F.2 H.8: the Next.js guide's nonce
 * policy tightened with `frame-src 'none'`, `base-uri 'none'` and the sign-in origin in
 * `form-action` (browsers apply `form-action` to the redirect that follows a form submission).
 * Development only: `'unsafe-eval'` (React's debugging information) and inline styles. The
 * `upgrade-insecure-requests` directive is left out for an `http://localhost` origin, which the
 * configuration admits for local runs only, because it would upgrade the page's own requests.
 */
export function buildContentSecurityPolicy(options: CspOptions): string {
  const nonce = `'nonce-${options.nonce}'`;
  const scriptSrc = options.development
    ? `script-src 'self' ${nonce} 'strict-dynamic' 'unsafe-eval'`
    : `script-src 'self' ${nonce} 'strict-dynamic'`;
  const styleSrc = options.development ? "style-src 'self' 'unsafe-inline'" : `style-src 'self' ${nonce}`;
  const directives = [
    "default-src 'self'",
    scriptSrc,
    styleSrc,
    "img-src 'self' data:",
    "font-src 'self'",
    "connect-src 'self'",
    "frame-src 'none'",
    "object-src 'none'",
    "base-uri 'none'",
    `form-action 'self' ${options.authOrigin}`,
    "frame-ancestors 'none'",
  ];
  if (options.dashboardOrigin.startsWith('https://')) {
    directives.push('upgrade-insecure-requests');
  }
  return directives.join('; ');
}

/** A fresh nonce: 16 bytes from the Web Crypto random source, base64. */
export function createNonce(): string {
  const bytes = crypto.getRandomValues(new Uint8Array(16));
  return btoa(String.fromCharCode(...bytes));
}

/**
 * The response headers of F.2 H.8 on every response the proxy handles: the policy, `nosniff`,
 * `Referrer-Policy: same-origin` (D-F13: `no-referrer` would make browsers send `Origin: null` on
 * the dashboard's own form posts), a closed Permissions-Policy, cross-origin isolation of the
 * window and resources, and `Cache-Control: no-store`.
 */
export function applySecurityHeaders(headers: Headers, contentSecurityPolicy: string): void {
  headers.set('Content-Security-Policy', contentSecurityPolicy);
  headers.set('X-Content-Type-Options', 'nosniff');
  headers.set('Referrer-Policy', 'same-origin');
  headers.set('Permissions-Policy', 'camera=(), microphone=(), geolocation=(), payment=()');
  headers.set('Cross-Origin-Opener-Policy', 'same-origin');
  headers.set('Cross-Origin-Resource-Policy', 'same-origin');
  headers.set('Cache-Control', 'no-store');
}
