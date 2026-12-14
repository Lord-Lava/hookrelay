import 'server-only';

/** The opaque session ID (F.2 H.3): a browser-session cookie; the server enforces the lifetimes. */
export const SESSION_COOKIE = '__Host-hr_session';
/** The pending login transaction's ID (F.2 H.2), 10 minutes. */
export const LOGIN_COOKIE = '__Host-hr_login';
/** The invitation stash entry (F.4); sign-out clears it already. */
export const INVITE_COOKIE = '__Host-hr_invite';
/** The loop breaker's marker (F.2 H.9), 60 seconds. */
export const ENDED_COOKIE = '__Host-hr_ended';
/**
 * The colour theme the visitor chose (`dark`, `light` or `system`; src/lib/theme.ts): a preference,
 * not a credential. It is independent of the session: sign-in, sign-out and account deletion leave
 * it alone, and the theme route never reads or writes another cookie.
 */
export const THEME_COOKIE = '__Host-hr_theme';

export const LOGIN_COOKIE_MAX_AGE_SECONDS = 600;
export const ENDED_COOKIE_MAX_AGE_SECONDS = 60;
/** 365 days: the theme choice outlives sessions, and a bounded Max-Age still expires it. */
export const THEME_COOKIE_MAX_AGE_SECONDS = 365 * 24 * 60 * 60;

/**
 * The `__Host-` prefix makes browsers require `Secure` and `Path=/` and refuse a `Domain`
 * attribute, so no sibling host of the same site can set or shadow these cookies. `SameSite=Lax`
 * keeps them off cross-site subrequests and cross-site POSTs; the proxy's Origin check covers the
 * same-site rest. Chromium and Firefox accept `Secure` cookies on `http://localhost`.
 */
const ATTRIBUTES = 'Path=/; Secure; HttpOnly; SameSite=Lax';

const VALUE = /^[A-Za-z0-9_-]+$/;

/** A `Set-Cookie` value; `maxAgeSeconds` undefined makes a browser-session cookie. */
export function serializeCookie(name: string, value: string, maxAgeSeconds?: number): string {
  if (!VALUE.test(value)) {
    throw new TypeError(`cookie ${name}: value outside base64url`);
  }
  const maxAge = maxAgeSeconds === undefined ? '' : `; Max-Age=${maxAgeSeconds}`;
  return `${name}=${value}; ${ATTRIBUTES}${maxAge}`;
}

/** A `Set-Cookie` value that deletes the cookie (the same prefix rules apply to a deletion). */
export function clearCookie(name: string): string {
  return `${name}=; ${ATTRIBUTES}; Max-Age=0`;
}

/** The first value of `name` in a `Cookie` request header, undefined when absent. */
export function readCookie(cookieHeader: string | null, name: string): string | undefined {
  if (cookieHeader === null) {
    return undefined;
  }
  for (const part of cookieHeader.split(';')) {
    const separator = part.indexOf('=');
    if (separator > 0 && part.slice(0, separator).trim() === name) {
      return part.slice(separator + 1).trim();
    }
  }
  return undefined;
}
