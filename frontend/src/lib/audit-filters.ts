import { isUuid } from '#lib/delivery-filters.ts';
import { ENVIRONMENT_LABELS } from '#lib/environments.ts';
import type { Environment } from '#lib/environments.ts';
import { parseKeysetPage, single } from '#lib/paging.ts';
import type { Checked, KeysetPage, Query } from '#lib/paging.ts';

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

/** The audit page's list section: the pager's links and "First page" return to it (F.7 UI review U7). */
export const AUDIT_LIST_FRAGMENT = '#audit-events';

/** The audit log's query, checked: the filter, the keyset page and what the page shows. */
export interface AuditQuery {
  readonly filters: Checked<AuditFilters>;
  readonly page: Checked<KeysetPage>;
  /** The filter's errors only, each shown at its field with the error summary. */
  readonly fieldErrors: Readonly<Record<string, string>>;
  /**
   * A malformed `cursor` or an out-of-range `limit`: no field holds them, so the page shows "This
   * page link is no longer valid" with "First page" instead of an error summary (F.7 UI review U6,
   * as F.6's deliveries list).
   */
  readonly pageLinkInvalid: boolean;
  /** The page size of the form and the links: the query's when valid, else the default. */
  readonly limit: number;
}

export function checkAuditQuery(query: Query, defaultLimit: number): AuditQuery {
  const filters = parseAuditFilters(query);
  const page = parseKeysetPage(query, { defaultLimit });
  return {
    filters,
    page,
    fieldErrors: filters.ok ? {} : filters.errors,
    pageLinkInvalid: !page.ok,
    limit: page.ok ? page.value.limit : defaultLimit,
  };
}

/** The first page of the filtered list, at the list's section. */
export function auditFirstPageHref(path: string, limit: number, filters: AuditFilters): string {
  return `${path}?${new URLSearchParams({ limit: String(limit), ...auditFilterParams(filters) }).toString()}${AUDIT_LIST_FRAGMENT}`;
}

export interface ProjectChoice {
  readonly id: string;
  /** The project's name with its environment ("checkout-api (Production)"). */
  readonly label: string;
}

/**
 * The project select's options: "All projects", the organization's projects, and the filtered
 * project when the list does not hold it (a project deleted since, or a link from elsewhere), as
 * "Project <first eight characters>…", so the select never shows "All projects" while the page is
 * filtered (F.7 UI review U8).
 */
export function auditProjectOptions(projects: readonly ProjectChoice[], filters: AuditFilters): readonly { readonly value: string; readonly label: string }[] {
  const listed = projects.map((project) => ({ value: project.id, label: project.label }));
  const current = filters.projectId;
  const unlisted = current === undefined || projects.some((project) => project.id === current) ? [] : [{ value: current, label: `Project ${current.slice(0, 8)}…` }];
  return [{ value: '', label: 'All projects' }, ...listed, ...unlisted];
}

/**
 * The project filter's form: the organization's projects as choices, or the project-ID field when
 * there are more than {@link AUDIT_PROJECT_CHOICES} or when the list could not be loaded (`null`):
 * then the page says so and offers to load it again, the events and the current filter staying
 * (CodeRabbit on #71: a failed list used to leave only "All projects").
 */
export function auditFilterChoices(
  projects: readonly { readonly id: string; readonly name: string; readonly environment: Environment }[] | null,
): { readonly choices: readonly ProjectChoice[] | null; readonly unavailable: boolean } {
  if (projects === null) {
    return { choices: null, unavailable: true };
  }
  if (projects.length > AUDIT_PROJECT_CHOICES) {
    return { choices: null, unavailable: false };
  }
  return { choices: projects.map((project) => ({ id: project.id, label: `${project.name} (${ENVIRONMENT_LABELS[project.environment]})` })), unavailable: false };
}

/** What the audit list's section shows for a loaded page. */
export type AuditListView = 'list' | 'page-link-invalid' | 'filtered-empty' | 'empty';

/**
 * An empty page reached by a cursor is a page link that no longer leads anywhere, filtered or not:
 * it offers the first page of the same filter (CodeRabbit on #71). An empty first page is "No
 * changes match these filters." when filtered, otherwise the first-use empty state.
 */
export function auditListView(page: { readonly empty: boolean; readonly cursor: string | undefined; readonly filtered: boolean }): AuditListView {
  if (!page.empty) {
    return 'list';
  }
  if (page.cursor !== undefined) {
    return 'page-link-invalid';
  }
  return page.filtered ? 'filtered-empty' : 'empty';
}
