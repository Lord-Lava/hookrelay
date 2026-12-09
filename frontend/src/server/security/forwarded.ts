import 'server-only';

/**
 * Request headers that proxy.ts sets on every request it forwards, overwriting whatever the client
 * sent, and that Server Components and the DAL read (docs/FRONTEND_PLAN.md section 5.3).
 */
export const NONCE_HEADER = 'x-nonce';
/** The request ID: a valid incoming `X-Request-Id`, else a new UUID; sent on to the backend. */
export const REQUEST_ID_HEADER = 'x-request-id';
/** Path and query being rendered, which `endSessionForRender` returns to after sign-in. */
export const RENDER_PATH_HEADER = 'x-hookrelay-path';

/** Next.js's cache-busting parameter of RSC requests; never part of a path to return to. */
const INTERNAL_SEARCH_PARAMS = ['_rsc'];

/** The path and query a browser should come back to: the request's, without Next.js's own parameters. */
export function renderPath(url: URL): string {
  const query = new URLSearchParams(url.search);
  for (const name of INTERNAL_SEARCH_PARAMS) {
    query.delete(name);
  }
  const search = query.toString();
  return search === '' ? url.pathname : `${url.pathname}?${search}`;
}
