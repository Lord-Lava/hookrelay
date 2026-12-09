import 'server-only';

import { plainTextResponse } from '#lib/plain-text.ts';

/** Methods that never change state; every other method is unsafe (docs/FRONTEND_PLAN.md section 4). */
const SAFE_METHODS: ReadonlySet<string> = new Set(['GET', 'HEAD', 'OPTIONS']);

export function isUnsafeMethod(method: string): boolean {
  return !SAFE_METHODS.has(method.toUpperCase());
}

/** The headers the check reads; a `Request`, a `NextRequest` and a plain `Headers` all qualify. */
interface HasHeaders {
  readonly headers: Pick<Headers, 'get'>;
}

/**
 * The exact Origin check of docs/FRONTEND_PLAN.md section 7. True only when all hold: an `Origin`
 * header is present; it is not `null` (never allowlisted, whatever produced it); it equals the
 * configured dashboard origin exactly (the serialized form that config.ts enforces); and
 * `Sec-Fetch-Site`, when the browser sends it, is `same-origin`. The dashboard, API and sign-in
 * hosts are one site, so `SameSite=Lax` alone does not stop a sibling host's form; this does.
 */
export function isSameOriginRequest(request: HasHeaders, dashboardOrigin: string): boolean {
  const origin = request.headers.get('origin');
  if (origin === null || origin === 'null' || origin !== dashboardOrigin) {
    return false;
  }
  const fetchSite = request.headers.get('sec-fetch-site');
  return fetchSite === null || fetchSite === 'same-origin';
}

/** The refusal of the proxy and of the route handlers: 403 "Forbidden", text/plain, no-store. */
export function forbiddenResponse(): Response {
  return plainTextResponse('Forbidden', 403);
}

/**
 * `assertSameOrigin` of section 7 for route handlers (defence in depth behind proxy.ts): the 403
 * response to return when the request fails {@link isSameOriginRequest}, otherwise `undefined`.
 */
export function assertSameOrigin(request: HasHeaders, dashboardOrigin: string): Response | undefined {
  return isSameOriginRequest(request, dashboardOrigin) ? undefined : forbiddenResponse();
}
