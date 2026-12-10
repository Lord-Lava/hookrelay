import { isUuid } from '#lib/delivery-filters.ts';
import { single } from '#lib/paging.ts';
import type { Checked, Query } from '#lib/paging.ts';

/**
 * The audit log's project filter (docs/FRONTEND_PLAN.md F.7 H; design E.19 and Q-D6), validated
 * before any value reaches a backend query string: absent or empty is every project; otherwise a
 * UUID. An invalid value is a field error, never a request. Pure; safe for client components.
 */

export interface AuditFilters {
  readonly projectId?: string;
}

/** The projects the filter lists as choices; above this many it is an ID field (as the deliveries' endpoint filter). */
export const AUDIT_PROJECT_CHOICES = 100;

export function parseAuditFilters(query: Query): Checked<AuditFilters> {
  const projectId = single(query, 'projectId');
  if (projectId === undefined || projectId === '') {
    return { ok: true, value: {} };
  }
  if (projectId === null || !isUuid(projectId)) {
    return { ok: false, errors: { projectId: 'Choose a project from the list, or all projects.' } };
  }
  return { ok: true, value: { projectId: projectId.toLowerCase() } };
}

/** The filter as query parameters, for the pager's links (a cursor is bound to it). */
export function auditFilterParams(filters: AuditFilters): Readonly<Record<string, string>> {
  return filters.projectId === undefined ? {} : { projectId: filters.projectId };
}
