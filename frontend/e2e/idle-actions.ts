import { expect, request as playwrightRequest } from '@playwright/test';
import type { Page, Request, Route } from '@playwright/test';

import { findIdleDeadline, replaceIdleDeadline } from '../test/support/idle-wire.ts';
import type { WireDeadline } from '../test/support/idle-wire.ts';

import { DASHBOARD, SESSION_COOKIE } from './support.ts';

/**
 * The idle warning's two Server Actions as the browser sees them (FRONTEND_PLAN F.9 J). The built
 * image's clock cannot be moved, so a test that needs the server to say "two minutes left" lets the
 * real action run (`route.fetch`, so a real extension really touches the session) and rewrites the
 * duration in its answer: the server's clock is the test's, independent of the browser's fake
 * clock (Playwright `page.clock`). An answer can also be held, to arrive after a resume. Every
 * other request passes untouched. The first idle answer of a page is its hydration read, which
 * names `getIdleDeadline()`'s action ID; any other action ID with an idle answer is
 * `extendSession()`. The answer's form is the one the standalone check proves on the real build
 * (test/support/idle-wire.ts).
 */

export type IdleActionKind = 'read' | 'extend';

/** The request header that marks a request of a document loaded after `IdleActions.install`. */
const DOCUMENT_MARKER = 'x-hookrelay-e2e-document';

/** What a test does with the next answer of a kind: a deadline, the real one, or a held answer. */
type Plan =
  | { readonly kind: 'answer'; readonly deadline: WireDeadline | ((real: WireDeadline) => WireDeadline) }
  | { readonly kind: 'hold'; readonly release: Promise<WireDeadline | null> }
  | { readonly kind: 'fail' };

export interface SeenAction {
  readonly kind: IdleActionKind;
  /** The real server's answer. */
  readonly real: WireDeadline;
  /** What the browser received. */
  readonly sent: WireDeadline;
}

export interface HeldAnswer {
  /** Resolves when the browser's request has reached the test (the real action has run). */
  readonly arrived: Promise<void>;
  /** Lets the answer go, with `deadline` or (null) the real one. */
  readonly release: (deadline?: WireDeadline | null) => void;
}

export function live(remainingMs: number, limit: 'idle' | 'absolute' = 'idle'): WireDeadline {
  return { session: 'live', remainingMs, limit };
}

export const ENDED: WireDeadline = { session: 'ended' };

export class IdleActions {
  readonly seen: SeenAction[] = [];
  readonly #plans: Record<IdleActionKind, Plan[]> = { read: [], extend: [] };
  /** Answers of a kind with no plan queued: the real one unless a test set a default. */
  readonly #defaults: Partial<Record<IdleActionKind, (real: WireDeadline) => WireDeadline>> = {};
  /** Requests that failed on purpose (a network failure the browser sees). */
  failed = 0;
  readonly #arrivals: Record<IdleActionKind, Array<() => void>> = { read: [], extend: [] };
  #readId: string | undefined;

  /**
   * Starts rewriting the page's idle answers; call it before the page loads. Only documents loaded
   * from now on are rewritten: an init script marks their requests (`DOCUMENT_MARKER`), and a
   * Server Action without the mark, such as the sign-in page's own deadline read still in flight
   * when the test left that page (main's Verify run 48668934286), passes untouched and is not
   * counted. The mark is removed before the request reaches the server.
   */
  static async install(page: Page): Promise<IdleActions> {
    const actions = new IdleActions();
    await page.addInitScript((marker) => {
      const original = window.fetch.bind(window);
      window.fetch = (input: RequestInfo | URL, init?: RequestInit): Promise<Response> => {
        const headers = new Headers(init?.headers ?? (input instanceof Request ? input.headers : undefined));
        headers.set(marker, '1');
        return original(input, { ...init, headers });
      };
    }, DOCUMENT_MARKER);
    await page.route(
      (url) => url.origin === DASHBOARD,
      (route, request) => actions.#handle(route, request),
    );
    return actions;
  }

  /** The next answer of `kind` is `deadline` (or computed from the real answer). */
  answer(kind: IdleActionKind, deadline: WireDeadline | ((real: WireDeadline) => WireDeadline)): void {
    this.#plans[kind].push({ kind: 'answer', deadline });
  }

  /** Every answer of `kind` without a queued plan, from now on (a server clock the test keeps). */
  answerAlways(kind: IdleActionKind, deadline: (real: WireDeadline) => WireDeadline): void {
    this.#defaults[kind] = deadline;
  }

  /** The next request of `kind` fails as a network failure would; the real action does not run. */
  fail(kind: IdleActionKind): void {
    this.#plans[kind].push({ kind: 'fail' });
  }

  /** The next answer of `kind` waits until the test releases it. */
  hold(kind: IdleActionKind): HeldAnswer {
    let release: (deadline: WireDeadline | null) => void = () => undefined;
    const released = new Promise<WireDeadline | null>((resolve) => {
      release = resolve;
    });
    let arrived: () => void = () => undefined;
    const arrival = new Promise<void>((resolve) => {
      arrived = resolve;
    });
    this.#plans[kind].push({ kind: 'hold', release: released });
    this.#arrivals[kind].push(arrived);
    return { arrived: arrival, release: (deadline = null) => release(deadline) };
  }

  /** The answers of `kind` the browser received so far. */
  count(kind: IdleActionKind): number {
    return this.seen.filter((action) => action.kind === kind).length;
  }

  /** Waits until the browser has received `count` answers of `kind`. */
  async received(kind: IdleActionKind, count: number): Promise<void> {
    await expect.poll(() => this.count(kind), { message: `${count} ${kind} answer(s) of the idle warning` }).toBeGreaterThanOrEqual(count);
  }

  async #handle(route: Route, request: Request): Promise<void> {
    const actionId = request.headers()['next-action'];
    const marked = request.headers()[DOCUMENT_MARKER] !== undefined;
    const headers = Object.fromEntries(Object.entries(request.headers()).filter(([name]) => name !== DOCUMENT_MARKER));
    if (request.method() !== 'POST' || actionId === undefined || !marked) {
      await route.fallback(marked ? { headers } : undefined);
      return;
    }
    const known: IdleActionKind | undefined = this.#readId === undefined ? undefined : actionId === this.#readId ? 'read' : 'extend';
    if (known !== undefined && this.#plans[known][0]?.kind === 'fail') {
      this.#plans[known].shift();
      this.failed += 1;
      await route.abort('failed');
      return;
    }
    const response = await route.fetch({ headers });
    const body = await response.text();
    const real = findIdleDeadline(body);
    if (real === null) {
      await route.fulfill({ response, body });
      return;
    }
    this.#readId ??= actionId;
    const kind: IdleActionKind = actionId === this.#readId ? 'read' : 'extend';
    const plan = this.#plans[kind].shift();
    let sent = real;
    const fallback = this.#defaults[kind];
    if (plan === undefined && fallback !== undefined) {
      sent = fallback(real);
    } else if (plan?.kind === 'answer') {
      sent = typeof plan.deadline === 'function' ? plan.deadline(real) : plan.deadline;
    } else if (plan?.kind === 'hold') {
      this.#arrivals[kind].shift()?.();
      sent = (await plan.release) ?? real;
    }
    this.seen.push({ kind, real, sent });
    const answerHeaders = Object.fromEntries(Object.entries(response.headers()).filter(([name]) => !['content-length', 'content-encoding', 'transfer-encoding'].includes(name)));
    await route.fulfill({ status: response.status(), headers: answerHeaders, body: sent === real ? body : replaceIdleDeadline(body, sent) });
  }
}

/**
 * Ends the page's BFF session on the server, as its absolute timeout or a sign-out elsewhere would,
 * while the page keeps its cookie: `POST /auth/logout` from a separate request context with the
 * page's session cookie and the dashboard's Origin, its redirect to Keycloak not followed. The
 * cookie travels only in that request's header.
 */
export async function endServerSession(page: Page): Promise<void> {
  const cookie = (await page.context().cookies(DASHBOARD)).find((candidate) => candidate.name === SESSION_COOKIE);
  expect(cookie !== undefined, 'the page holds a session cookie').toBe(true);
  const context = await playwrightRequest.newContext({ baseURL: DASHBOARD, ignoreHTTPSErrors: true });
  try {
    const response = await context.post('/auth/logout', {
      headers: { Origin: DASHBOARD, Cookie: `${SESSION_COOKIE}=${cookie?.value ?? ''}` },
      maxRedirects: 0,
    });
    expect(response.status(), 'the BFF signed the session out').toBe(303);
  } finally {
    await context.dispose();
  }
}

/** The idle warning's dialog (closed, it is not in the accessibility tree). */
export function idleDialog(page: Page): ReturnType<Page['locator']> {
  return page.locator('dialog[data-idle-warning]');
}

/** The current fake time of the page's clock (`Date.now()` in the page). */
export function pageNow(page: Page): Promise<number> {
  return page.evaluate(() => Date.now());
}

/**
 * Records every opening and closing of the idle warning's dialog, across navigations: a
 * MutationObserver installed before any page script reports each change of the dialog's `open`
 * attribute on the console, where Playwright collects it (as recordCspViolations does). So a test
 * can prove the dialog never opened, or did not open again, even after the page has navigated.
 */
export async function recordIdleDialog(page: Page): Promise<string[]> {
  const changes: string[] = [];
  page.on('console', (message) => {
    const text = message.text();
    if (text.startsWith('idle-dialog ')) {
      changes.push(text.slice('idle-dialog '.length));
    }
  });
  await page.addInitScript(() => {
    new MutationObserver((records) => {
      for (const record of records) {
        const target = record.target;
        if (target instanceof HTMLDialogElement && target.hasAttribute('data-idle-warning')) {
          console.log(`idle-dialog ${target.open ? 'open' : 'closed'}`);
        }
      }
    }).observe(document, { subtree: true, attributes: true, attributeFilter: ['open'] });
  });
  return changes;
}

/**
 * The server's session as the test keeps it: its own clock (advanced by the test only, independent
 * of the browser's fake clock), `createdAt` and `lastSeenAt`, and the store's rules (an ordinary
 * request touches at most once a minute, "Stay signed in" always; the absolute deadline never
 * moves). Its deadline is what the rewritten answers carry.
 */
export class ServerSession {
  now = 0;
  #createdAt: number;
  #lastSeenAt: number;
  readonly #idleMs: number;
  readonly #absoluteMs: number;

  constructor(options: { readonly idleMs?: number; readonly absoluteMs?: number; readonly createdAgoMs?: number; readonly lastSeenAgoMs?: number } = {}) {
    this.#idleMs = options.idleMs ?? 30 * 60_000;
    this.#absoluteMs = options.absoluteMs ?? 12 * 60 * 60_000;
    this.#createdAt = -(options.createdAgoMs ?? 0);
    this.#lastSeenAt = -(options.lastSeenAgoMs ?? 0);
  }

  advance(milliseconds: number): void {
    this.now += milliseconds;
  }

  /** A request of the browser (a soft navigation): `lastSeenAt` moves at most once a minute. */
  request(): void {
    if (this.now - this.#lastSeenAt >= 60_000) {
      this.#lastSeenAt = this.now;
    }
  }

  /** "Stay signed in": `touch` without the throttle. */
  extend(): void {
    this.#lastSeenAt = this.now;
  }

  deadline(): WireDeadline {
    const idleAt = this.#lastSeenAt + this.#idleMs;
    const absoluteAt = this.#createdAt + this.#absoluteMs;
    const remaining = Math.min(idleAt, absoluteAt) - this.now;
    return remaining > 0 ? live(remaining, absoluteAt <= idleAt ? 'absolute' : 'idle') : ENDED;
  }
}
