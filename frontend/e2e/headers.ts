import { expect } from '@playwright/test';

import { SIGN_IN_HOST } from './support.ts';

/**
 * The security headers of the dashboard's responses (docs/FRONTEND_PLAN.md F.9 I; F.2 H.8 and F.3
 * H.3), shared by e2e/headers-all-routes.spec.ts and the pages that need another user or state
 * (the forbidden page, the unverified /verify-email): the full nonce Content-Security-Policy,
 * `nosniff`, `Referrer-Policy: same-origin`, the closed Permissions-Policy, cross-origin isolation,
 * `Cache-Control: no-store`, HSTS from Caddy, and no Server or Via banner.
 */

export interface HeaderEntry {
  readonly name: string;
  readonly value: string;
}

/** The production policy of src/server/security/csp.ts for the e2e stack's origins, with `nonce`. */
export function expectedPolicy(nonce: string): string {
  return [
    "default-src 'self'",
    `script-src 'self' 'nonce-${nonce}' 'strict-dynamic'`,
    `style-src 'self' 'nonce-${nonce}'`,
    "img-src 'self' data:",
    "font-src 'self'",
    "connect-src 'self'",
    "frame-src 'none'",
    "object-src 'none'",
    "base-uri 'none'",
    `form-action 'self' ${SIGN_IN_HOST}`,
    "frame-ancestors 'none'",
    'upgrade-insecure-requests',
  ].join('; ');
}

/** Checks one response's headers (`headersArray()`) and returns its nonce. */
export function expectSecurityHeaders(headers: readonly HeaderEntry[], label: string): string {
  const values = (name: string): string[] => headers.filter((header) => header.name.toLowerCase() === name).map((header) => header.value);
  const [policy = ''] = values('content-security-policy');
  const nonce = /'nonce-([A-Za-z0-9+/=]{24})'/.exec(policy)?.[1] ?? '';
  expect(values('content-security-policy'), `one Content-Security-Policy on ${label}`).toHaveLength(1);
  expect(policy, `the policy of ${label}`).toBe(expectedPolicy(nonce));
  expect(values('x-content-type-options'), label).toEqual(['nosniff']);
  expect(values('referrer-policy'), label).toEqual(['same-origin']);
  expect(values('permissions-policy'), label).toEqual(['camera=(), microphone=(), geolocation=(), payment=()']);
  expect(values('cross-origin-opener-policy'), label).toEqual(['same-origin']);
  expect(values('cross-origin-resource-policy'), label).toEqual(['same-origin']);
  const cacheControl = values('cache-control');
  expect(cacheControl, `one Cache-Control on ${label}`).toHaveLength(1);
  expect((cacheControl[0] ?? '').split(',').map((directive) => directive.trim()), label).toContain('no-store');
  expect(values('strict-transport-security'), label).toEqual(['max-age=31536000; includeSubDomains']);
  expect(values('server'), label).toEqual([]);
  expect(values('via'), label).toEqual([]);
  return nonce;
}
