// The errors reference (docs/DEVELOPER_DOCS_PLAN.md Sections 5.7 and 6.7, step DD.4): every error
// status that a public operation of the projection can answer with, and for each status the
// operations that answer with it, the condition each operation's contract states and the detail
// sentence of the contract's problem example. The errors page (src/components/reference/StatusIndex.astro)
// renders it, and scripts/check-completeness.ts checks the built page against it, so a status of a
// public operation that the page does not list fails the build. What a client should do about each
// status is the written text of remedies.json (`statusActions`), keyed by status: a status without
// an action, or an action for a status no public operation answers with, fails both.
import type { Json, JsonObject } from '../../scripts/public-openapi.ts';
import type { Reference } from './model.ts';
import { responseAnchor, statusTitle } from './format.ts';

/** One operation's use of an error status. */
export interface StatusUse {
  operationId: string;
  method: string;
  path: string;
  /** The operation page's anchor of this response. */
  href: string;
  /** The operation's condition for the status (its response description). */
  condition: string;
  /** The reusable problem response it references, or null for an inline response. */
  component: string | null;
  /** The detail sentences of the response's examples. */
  details: string[];
}

export interface ErrorStatus {
  status: string;
  title: string;
  uses: StatusUse[];
}

/** An error status: a three-digit status of 400 or above (not a range such as 4XX, not default). */
export function isErrorStatus(status: string): boolean {
  return /^[45]\d\d$/.test(status);
}

function isObject(value: Json | undefined): value is JsonObject {
  return value !== null && value !== undefined && typeof value === 'object' && !Array.isArray(value);
}

/** The anchor of a status's section on the errors page: 409 -> status-409. */
export function statusAnchor(status: string): string {
  return `status-${status}`;
}

/** Every error status of the public operations, in ascending order, with the operations in contract order. */
export function errorStatuses(model: Reference): ErrorStatus[] {
  const byStatus = new Map<string, StatusUse[]>();
  for (const operation of model.operations) {
    for (const response of operation.responses.filter((entry) => isErrorStatus(entry.status))) {
      const details = response.content.map((media) => media.example)
        .filter(isObject).map((example) => example.detail)
        .filter((detail): detail is string => typeof detail === 'string' && detail.length > 0);
      const uses = byStatus.get(response.status) ?? [];
      uses.push({ operationId: operation.operationId, method: operation.method.toUpperCase(), path: operation.path,
        href: `${operation.route}#${responseAnchor(response.status)}`, condition: response.description,
        component: response.component, details: [...new Set(details)] });
      byStatus.set(response.status, uses);
    }
  }
  return [...byStatus.entries()].sort(([first], [second]) => first.localeCompare(second))
    .map(([status, uses]) => ({ status, title: statusTitle(status), uses }));
}

/** The problems of remedies.json's statusActions against the statuses (missing and unknown). */
export function statusActionProblems(statuses: readonly ErrorStatus[], actions: Record<string, string>): string[] {
  const problems: string[] = [];
  for (const { status } of statuses) {
    if (typeof actions[status] !== 'string' || actions[status]!.trim() === '') {
      problems.push(`the error status ${status} has no client action in remedies.json (statusActions)`);
    }
  }
  for (const status of Object.keys(actions)) {
    if (!statuses.some((entry) => entry.status === status)) {
      problems.push(`remedies.json has a client action for ${status}, which no public operation answers with`);
    }
  }
  return problems;
}
