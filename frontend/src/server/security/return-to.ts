import 'server-only';

/** Where a sign-in lands when `returnTo` is absent or refused (docs/FRONTEND_PLAN.md section 5.4). */
export const DEFAULT_RETURN_TO = '/organizations';

const MAX_LENGTH = 512;
const RAW_ALLOWED = /^[\x21-\x7E]*$/;
const DECODED_ALLOWED = /^[\x20-\x7E]*$/;

function isAuthPath(pathname: string): boolean {
  return pathname === '/auth' || pathname.startsWith('/auth/');
}

/**
 * The `returnTo` algorithm of docs/FRONTEND_PLAN.md section 5.4, used by `/auth/login`,
 * `/auth/session-ended`, the callback and the proxy's sign-in redirect. It returns a same-origin
 * path and query (never the raw input, never a fragment), or {@link DEFAULT_RETURN_TO} for any
 * value it refuses. The once-decoded path is checked against `/auth` as well, so an encoded
 * letter (`/%61uth/login`) cannot send a finished sign-in back into the sign-in routes.
 */
export function validateReturnTo(raw: string | null | undefined, dashboardOrigin: string): string {
  if (raw === null || raw === undefined) {
    return DEFAULT_RETURN_TO;
  }
  // (1) length, printable ASCII without space, no backslash
  if (raw.length > MAX_LENGTH || !RAW_ALLOWED.test(raw) || raw.includes('\\')) {
    return DEFAULT_RETURN_TO;
  }
  // (2) a path, never a scheme-relative URL
  if (!raw.startsWith('/') || raw.startsWith('//')) {
    return DEFAULT_RETURN_TO;
  }
  // (3) decode once; no `//`, backslash or control character may appear after decoding
  let decoded: string;
  try {
    decoded = decodeURIComponent(raw);
  } catch {
    return DEFAULT_RETURN_TO;
  }
  if (decoded.includes('//') || decoded.includes('\\') || !DECODED_ALLOWED.test(decoded)) {
    return DEFAULT_RETURN_TO;
  }
  // (4) same origin after the WHATWG parser's normalisation
  let url: URL;
  let decodedUrl: URL;
  try {
    url = new URL(raw, dashboardOrigin);
    decodedUrl = new URL(decoded, dashboardOrigin);
  } catch {
    return DEFAULT_RETURN_TO;
  }
  if (url.origin !== dashboardOrigin || decodedUrl.origin !== dashboardOrigin) {
    return DEFAULT_RETURN_TO;
  }
  // (5) never back into the sign-in routes, raw or decoded
  if (isAuthPath(url.pathname) || isAuthPath(decodedUrl.pathname)) {
    return DEFAULT_RETURN_TO;
  }
  // (6) path and query of the parsed URL only
  return url.pathname + url.search;
}
