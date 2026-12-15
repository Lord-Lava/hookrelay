import 'server-only';

/**
 * The paths the proxy serves without a session cookie (docs/FRONTEND_PLAN.md section 5.3); every
 * other path is protected by default. Exact paths only: route groups such as `(dashboard)` are not
 * part of any URL, so the list is defined by paths, never by groups. `public/` holds only
 * `favicon.ico`, which the proxy matcher excludes; the licence notices are a route handler
 * (`/third-party-notices`), not a file in `public/`.
 */
export const PUBLIC_PATHS: ReadonlySet<string> = new Set([
  '/',
  '/signed-out',
  '/auth/login',
  '/auth/callback',
  '/auth/logout',
  '/auth/session-ended',
  '/auth/sign-in-unavailable',
  '/invitations/accept',
  '/invitations/stash',
  '/healthz',
  '/third-party-notices',
]);

export function isPublicPath(pathname: string): boolean {
  return PUBLIC_PATHS.has(pathname);
}
