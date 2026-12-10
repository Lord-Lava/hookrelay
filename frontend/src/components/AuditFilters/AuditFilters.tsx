import { button } from '#components/Button/Button.tsx';
import { ErrorSummary } from '#components/ErrorSummary/ErrorSummary.tsx';
import { SelectField, TextField } from '#components/Field/Field.tsx';
import Link from '#components/Link/Link.tsx';
import { auditProjectOptions } from '#lib/audit-filters.ts';
import type { AuditFilters as Filters, ProjectChoice } from '#lib/audit-filters.ts';

import styles from './AuditFilters.module.css';

export interface AuditFiltersProps {
  /** The audit page's path; the form is a GET form to it (bookmarkable). */
  readonly path: string;
  readonly limit: number;
  /** The query's `projectId` as the page received it (raw, so a refused value is shown again). */
  readonly projectId: string;
  /** The valid filter, for the select's current choice. */
  readonly filters: Filters;
  /** The filter's field errors (no request was made); a broken page link is the page's own view. */
  readonly errors: Readonly<Record<string, string>>;
  /** The organization's projects (`GET …/projects`, decision Q-D6), or null (above 100, or not loaded): then an ID field. */
  readonly projects: readonly ProjectChoice[] | null;
  /** Set when the project list could not be loaded: the same page, to load it again. */
  readonly projectsRetryHref?: string | undefined;
}

const FIELD_ID = 'audit-filter-project';

/**
 * The audit log's project filter (docs/FRONTEND_PLAN.md F.7 H, design E.19): a GET form with
 * "All projects" and the organization's projects (and the filtered project when the list does not
 * hold it), and "Clear filters" while one applies (design D.6). The page validates the value before
 * any request; a refused value comes back as a field error, shown in the error summary.
 */
export function AuditFilters({ path, limit, projectId, filters, errors, projects, projectsRetryHref }: AuditFiltersProps) {
  const error = errors['projectId'];
  const invalid = Object.keys(errors).length > 0;
  return (
    <form method="get" action={path} className={styles['filters']} aria-label="Filter the audit log">
      {invalid ? <ErrorSummary result={errors} errors={error === undefined ? [] : [[FIELD_ID, error]]} message="Check the highlighted fields." /> : null}
      <input type="hidden" name="limit" value={String(limit)} />
      <div className={styles['row']}>
        {projects === null ? (
          <TextField
            id={FIELD_ID}
            name="projectId"
            label="Project ID"
            hint={
              projectsRetryHref === undefined
                ? "This organization has more than 100 projects; enter one's ID, or leave it empty for all."
                : "Enter a project's ID, or leave it empty for all."
            }
            defaultValue={projectId}
            error={error}
            autoComplete="off"
            spellCheck={false}
          />
        ) : (
          <SelectField
            id={FIELD_ID}
            name="projectId"
            label="Project"
            options={auditProjectOptions(projects, filters)}
            defaultValue={filters.projectId ?? ''}
            error={error}
          />
        )}
        <div className={styles['actions']}>
          <button type="submit" className={button.secondary}>
            Apply
          </button>
          {projectId === '' ? null : <Link href={`${path}?${new URLSearchParams({ limit: String(limit) }).toString()}`}>Clear filters</Link>}
        </div>
      </div>
      {projectsRetryHref === undefined ? null : (
        <p className={styles['note']}>
          The project list could not be loaded. <Link href={projectsRetryHref}>Load the project list again</Link>
        </p>
      )}
    </form>
  );
}
