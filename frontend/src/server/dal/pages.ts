import 'server-only';

import { notFound, redirect } from 'next/navigation';
import { cache } from 'react';

import type { BackendResult } from '#server/backend/client.ts';
import { isBackendError } from '#server/backend/problems.ts';
import { getBff } from '#server/bff.ts';
import { getOrganization } from '#server/dal/organizations.ts';
import type { OrganizationView } from '#server/dal/organizations.ts';
import { pageProblem } from '#server/dal/render.ts';
import type { ConsoleCaller, PageProblem } from '#server/dal/render.ts';
import { consoleCallerOf, currentRequestId, verifySession } from '#server/dal/session.ts';
import type { Session } from '#server/session/store.ts';

/**
 * The pages' and Server Actions' side of the DAL (Next.js adapters): one console read as a page
 * outcome, the organization of the path memoised per render, and the context of an action.
 */

export type Loaded<T> =
  | { readonly kind: 'ok'; readonly value: T }
  | { readonly kind: 'problem'; readonly problem: PageProblem; readonly requestId: string };

/**
 * One console read for a page. An unverified email redirects to `/verify-email`; every other
 * problem, and a backend failure (timeout, an answer outside the contract), is returned for the
 * page to show (not found, permission, wait, or the request ID), and logged without data.
 */
export async function load<T>(read: (call: ConsoleCaller) => Promise<BackendResult<T>>): Promise<Loaded<T>> {
  const session = await verifySession();
  const call = await consoleCallerOf(session);
  const requestId = await currentRequestId();
  const bff = getBff();
  const started = bff.clock();
  const logProblem = (status: number): void =>
    bff.log.request({
      level: 'warn',
      requestId,
      route: 'render',
      method: 'GET',
      outcome: 'backend_error',
      status,
      durationMs: bff.clock() - started,
      userSubject: session.subject,
    });
  let result: BackendResult<T>;
  try {
    result = await read(call);
  } catch (error) {
    if (isBackendError(error)) {
      logProblem(502);
      return { kind: 'problem', problem: { kind: 'error' }, requestId };
    }
    throw error;
  }
  if (result.ok) {
    return { kind: 'ok', value: result.value };
  }
  const problem = pageProblem(result.problem);
  if (problem.kind === 'verify-email') {
    redirect('/verify-email');
  }
  if (problem.kind !== 'not-found') {
    logProblem(result.problem.status);
  }
  return { kind: 'problem', problem, requestId };
}

/** The organization of the path, once per render for the layout, the page and its metadata. */
export const loadOrganization = cache(
  (organizationId: string): Promise<Loaded<OrganizationView>> => load((call) => getOrganization(call, organizationId)),
);

export interface ActionContext {
  readonly session: Session;
  readonly call: ConsoleCaller;
  readonly requestId: string;
  readonly started: number;
}

/** A Server Action's context: the session verified again (never trusted from the page), its calls. */
export async function actionContext(): Promise<ActionContext> {
  const started = getBff().clock();
  const session = await verifySession();
  return { session, call: await consoleCallerOf(session), requestId: await currentRequestId(), started };
}

/** A page's 404: Next.js renders `not-found.tsx` with status 404; another organization's ID included. */
export function orNotFound<T>(loaded: Loaded<T>): Loaded<T> {
  if (loaded.kind === 'problem' && loaded.problem.kind === 'not-found') {
    notFound();
  }
  return loaded;
}

const UUID = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i;

/**
 * The organization of the path: a UUID segment, never a cookie or browser storage (F.4 H.1 and I);
 * anything else is "not found" without a backend call.
 */
export async function organizationParam(params: Promise<{ readonly organizationId: string }>): Promise<string> {
  const { organizationId } = await params;
  if (!UUID.test(organizationId)) {
    notFound();
  }
  return organizationId.toLowerCase();
}
