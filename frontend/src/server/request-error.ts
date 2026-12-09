import 'server-only';

import type { Logger } from '#server/log.ts';
import { REQUEST_ID_HEADER } from '#server/security/forwarded.ts';

/** What `onRequestError` receives (Next.js 16.5 `Instrumentation.onRequestError`), as far as it is read here. */
export interface CapturedRequest {
  readonly headers: Readonly<Record<string, string | string[] | undefined>>;
}

export interface CapturedContext {
  readonly routeType: string;
  readonly routePath: string;
}

function digestOf(error: unknown): string | undefined {
  if (typeof error !== 'object' || error === null || !('digest' in error)) {
    return undefined;
  }
  const { digest } = error;
  return typeof digest === 'string' ? digest : undefined;
}

/**
 * Logs a server error that Next.js captured with the request's ID (the proxy's `x-request-id` on
 * the forwarded request) and the error's digest, which error.tsx shows: support finds the request
 * from either identifier (design D.19). The error's message and stack, the path and the other
 * headers are never logged.
 */
export function reportRequestError(log: Logger, error: unknown, request: CapturedRequest, context: CapturedContext): void {
  const header = request.headers[REQUEST_ID_HEADER];
  log.requestError({
    requestId: Array.isArray(header) ? header[0] : header,
    digest: digestOf(error),
    routeType: context.routeType,
    routePath: context.routePath,
  });
}
