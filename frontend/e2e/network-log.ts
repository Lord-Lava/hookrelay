import { expect } from '@playwright/test';
import type { BrowserContext, Request, Response } from '@playwright/test';

import { holdsSecret, redactedUrl } from './secret-forms.ts';

/**
 * The browser's network log of the one-time secret journeys (FRONTEND_PLAN F.5 M and F.6 H.5): every
 * request and response of a context, with bodies and every header (`allHeaders`, Set-Cookie,
 * Location and Cookie included), read as soon as they arrive; it waits until no request is in
 * flight and fails closed on anything it could not read. Moved here from api-keys.spec.ts in F.6,
 * unchanged, so the endpoint journeys use the same checks. Every URL it names in a failure message or
 * a carrier is {@link redactedUrl}'s origin and path: a query can hold the very token being looked
 * for (F.7 tests review T9).
 */

/** A response of the browser's network log with its body and headers, read as soon as it arrived. */
export interface LoggedResponse {
  readonly url: string;
  readonly method: string;
  readonly status: number;
  readonly cacheControl: string | undefined;
  readonly isServerAction: boolean;
  /** Null when the browser kept no body (a redirect, 204, or a body the browser could not give). */
  readonly body: string | null;
  /** Every header as "name: value" lines, Set-Cookie included (`allHeaders`); null when unreadable. */
  readonly headers: string | null;
}

/** A request of the browser's network log: what the browser sent. */
export interface LoggedRequest {
  readonly url: string;
  readonly postData: string;
  /** Every header as "name: value" lines, Cookie included (`allHeaders`; `headers` omits it); null when unreadable. */
  readonly headers: string | null;
  /** A Server Action request that failed: its answer, which could carry a secret, never arrived. */
  readonly failedServerAction: boolean;
}

export interface NetworkLog {
  /**
   * Waits until no request of the context is in flight (each finished or failed, so every body has
   * arrived), then for every read so far. Call it before a navigation, after which the browser may
   * discard a body that was still streaming (a Server Action's answer) or abort a request whose
   * answer has not arrived yet. A request the page starts in the very moment of the call may not
   * be known yet; in this journey each call follows an assertion on the page's settled state.
   */
  readonly settled: () => Promise<{ readonly responses: LoggedResponse[]; readonly requests: LoggedRequest[] }>;
}

function headerLines(headers: Record<string, string>): string {
  return Object.entries(headers)
    .map(([name, value]) => `${name}: ${value}`)
    .join('\n');
}

/** Logs every request and response of a browser context; bodies and headers are read at once. */
export function networkLog(context: BrowserContext): NetworkLog {
  const pending: Promise<LoggedResponse>[] = [];
  const requests: Request[] = [];
  const inFlight = new Set<Request>();
  const failed = new Set<Request>();
  context.on('request', (request) => {
    requests.push(request);
    inFlight.add(request);
  });
  context.on('requestfinished', (request) => inFlight.delete(request));
  context.on('requestfailed', (request) => {
    inFlight.delete(request);
    failed.add(request);
  });
  context.on('response', (response: Response) => {
    const request = response.request();
    pending.push(
      Promise.all([
        response.body().then(
          (body): string | null => body.toString('latin1'),
          (): string | null => null,
        ),
        response.allHeaders().then(headerLines, (): string | null => null),
      ]).then(([body, headers]) => ({
        url: response.url(),
        method: request.method(),
        status: response.status(),
        cacheControl: response.headers()['cache-control'],
        isServerAction: request.headers()['next-action'] !== undefined,
        body,
        headers,
      })),
    );
  });
  return {
    settled: async () => {
      await expect.poll(() => [...inFlight].map((request) => `${request.method()} ${redactedUrl(request.url())}`), { message: 'requests still in flight' }).toEqual([]);
      const sent = await Promise.all(
        requests.map(async (request) => ({
          url: request.url(),
          postData: request.postData() ?? '',
          headers: await request.allHeaders().then(headerLines, (): string | null => null),
          failedServerAction: failed.has(request) && request.headers()['next-action'] !== undefined,
        })),
      );
      return { responses: await Promise.all(pending), requests: sent };
    },
  };
}

/**
 * Where `secret` travelled: the responses whose body holds it, and the responses and requests that
 * carry it anywhere else (a header such as Set-Cookie, Location or Cookie; a request URL or body), as
 * written, percent-encoded or form-encoded. It
 * fails when anything that could hold the secret was not readable: a response body (files under
 * /_next/static/ are the image's build output, and the browser may not hand out a preloaded font's
 * body, so they cannot hold a key created at run time), the headers of a response or request, or
 * the answer of a Server Action request that failed.
 */
export function secretCarriers(
  log: { readonly responses: readonly LoggedResponse[]; readonly requests: readonly LoggedRequest[] },
  secret: string,
): { readonly bodies: LoggedResponse[]; readonly elsewhere: string[] } {
  const unreadable = [
    ...log.responses
      .filter(
        (entry) =>
          entry.body === null &&
          !(entry.status >= 300 && entry.status < 400) &&
          entry.status !== 204 &&
          !new URL(entry.url).pathname.startsWith('/_next/static/'),
      )
      .map((entry) => `body of ${entry.method} ${redactedUrl(entry.url)} ${entry.status}`),
    ...log.responses.filter((entry) => entry.headers === null).map((entry) => `headers of ${entry.method} ${redactedUrl(entry.url)} ${entry.status}`),
    ...log.requests.filter((entry) => entry.headers === null).map((entry) => `headers of the request ${redactedUrl(entry.url)}`),
    ...log.requests.filter((entry) => entry.failedServerAction).map((entry) => `answer of the failed Server Action request ${redactedUrl(entry.url)}`),
  ];
  expect(unreadable, 'parts of the network log that could not be read').toEqual([]);
  // Every check matches the secret as written, percent-encoded and form-encoded (./secret-forms.ts).
  const holds = (text: string | null): boolean => text !== null && holdsSecret(text, secret);
  return {
    bodies: log.responses.filter((entry) => holds(entry.body)),
    elsewhere: [
      ...log.responses.filter((entry) => holds(entry.headers)).map((entry) => `response headers of ${entry.method} ${redactedUrl(entry.url)}`),
      ...log.requests.filter((entry) => holds(entry.url) || holds(entry.postData) || holds(entry.headers)).map((entry) => `request ${redactedUrl(entry.url)}`),
    ],
  };
}
